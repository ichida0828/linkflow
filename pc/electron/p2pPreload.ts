/**
 * P2P 用の非表示ウィンドウの preload。
 * ここで RTCPeerConnection / DataChannel を動かし、main とは IPC でバイナリをやり取りする。
 * サンドボックス内で動くため、electron 以外の自作モジュールは読み込まない（型だけの import は消える）。
 * SDP・ICE 候補（IP を含む）はログに出さず、保存もしない。
 */
import { ipcRenderer } from 'electron';

const CMD_CHANNEL = 'linkflow:p2p:cmd';
const EVT_CHANNEL = 'linkflow:p2p:evt';
const CHANNEL_LABEL = 'linkflow';
/** 切れかけ（disconnected）がこの時間続いたら閉じたものとして中継へ戻す */
const DISCONNECTED_GRACE_MS = 5000;
/** 送信待ちの報告の最短間隔 */
const BUFFERED_REPORT_INTERVAL_MS = 50;
/**
 * DataChannel の送信待ちがこれを超えたら、手元の列に貯めて待つ。
 * Chromium は送信待ちが約 16 MiB を超えると send() が失敗し、DataChannel が閉じてしまう
 * （大きなファイルを一気に流し込むと P2P が切れていた）。
 */
const SEND_HIGH_WATER_BYTES = 4 * 1024 * 1024;
/** 送信待ちがこれを下回ったら、手元の列の続きを送る */
const SEND_LOW_WATER_BYTES = 1024 * 1024;

type Cmd =
  | { k: 'start'; iceServers: Array<{ urls: string }> }
  | { k: 'answer'; sdp: string }
  | { k: 'ice'; candidate: string; sdpMid: string | null; sdpMLineIndex: number | null }
  | { k: 'send'; data: Uint8Array }
  | { k: 'close' };

let pc: RTCPeerConnection | null = null;
let dc: RTCDataChannel | null = null;
let remoteSet = false;
let pendingIce: RTCIceCandidateInit[] = [];
let closedReported = false;
let disconnectTimer: ReturnType<typeof setTimeout> | null = null;
let lastBufferedReportAt = 0;
let bufferedReportTimer: ReturnType<typeof setTimeout> | null = null;
/** DataChannel に渡す前に待たせている断片（順番を守るため、列があるあいだは新しい断片も後ろに並べる） */
let sendQueue: ArrayBuffer[] = [];
let sendQueueBytes = 0;

function emit(evt: Record<string, unknown>): void {
  ipcRenderer.send(EVT_CHANNEL, evt);
}

function reportClosed(): void {
  if (closedReported) return;
  closedReported = true;
  emit({ k: 'closed' });
}

function reportBuffered(): void {
  if (!dc) return;
  const now = Date.now();
  const wait = lastBufferedReportAt + BUFFERED_REPORT_INTERVAL_MS - now;
  if (wait > 0) {
    if (!bufferedReportTimer) {
      bufferedReportTimer = setTimeout(() => {
        bufferedReportTimer = null;
        reportBuffered();
      }, wait);
    }
    return;
  }
  lastBufferedReportAt = now;
  // 手元の列も送信待ちに数える（main は画面フレームを捨てるかどうかをこれで決める）
  emit({ k: 'buffered', n: dc.bufferedAmount + sendQueueBytes });
}

function toArrayBuffer(view: Uint8Array): ArrayBuffer {
  // Uint8Array の背後の ArrayBuffer をそのまま渡すため、ずれがあれば切り出す
  return view.byteOffset === 0 && view.byteLength === view.buffer.byteLength
    ? (view.buffer as ArrayBuffer)
    : (view.buffer.slice(view.byteOffset, view.byteOffset + view.byteLength) as ArrayBuffer);
}

/** 手元の列を、送信待ちが上限に届くまで DataChannel に渡す */
function drainSendQueue(channel: RTCDataChannel): void {
  while (sendQueue.length > 0 && channel.readyState === 'open') {
    if (channel.bufferedAmount >= SEND_HIGH_WATER_BYTES) return;
    const next = sendQueue[0];
    channel.send(next);
    sendQueue.shift();
    sendQueueBytes -= next.byteLength;
  }
}

function enqueueSend(channel: RTCDataChannel, data: ArrayBuffer): void {
  sendQueue.push(data);
  sendQueueBytes += data.byteLength;
  drainSendQueue(channel);
}

function teardown(): void {
  if (disconnectTimer) {
    clearTimeout(disconnectTimer);
    disconnectTimer = null;
  }
  if (bufferedReportTimer) {
    clearTimeout(bufferedReportTimer);
    bufferedReportTimer = null;
  }
  sendQueue = [];
  sendQueueBytes = 0;
  const oldDc = dc;
  const oldPc = pc;
  dc = null;
  pc = null;
  remoteSet = false;
  pendingIce = [];
  try {
    if (oldDc) {
      oldDc.onopen = null;
      oldDc.onclose = null;
      oldDc.onerror = null;
      oldDc.onmessage = null;
      oldDc.close();
    }
  } catch {
    // 閉じるときのエラーは無視
  }
  try {
    if (oldPc) {
      oldPc.onicecandidate = null;
      oldPc.onconnectionstatechange = null;
      oldPc.close();
    }
  } catch {
    // 閉じるときのエラーは無視
  }
}

async function start(iceServers: Array<{ urls: string }>): Promise<void> {
  teardown();
  closedReported = false;
  const conn = new RTCPeerConnection({ iceServers });
  pc = conn;

  conn.onicecandidate = (e) => {
    if (pc !== conn) return;
    // candidate が null のときは収集の終わり。相手へは空の candidate で知らせる
    emit({
      k: 'ice',
      candidate: e.candidate ? e.candidate.candidate : '',
      sdpMid: e.candidate ? e.candidate.sdpMid : null,
      sdpMLineIndex: e.candidate ? e.candidate.sdpMLineIndex : null
    });
  };

  conn.onconnectionstatechange = () => {
    if (pc !== conn) return;
    const state = conn.connectionState;
    if (state === 'failed' || state === 'closed') {
      reportClosed();
    } else if (state === 'disconnected') {
      if (!disconnectTimer) {
        disconnectTimer = setTimeout(() => {
          disconnectTimer = null;
          if (pc === conn && conn.connectionState !== 'connected') reportClosed();
        }, DISCONNECTED_GRACE_MS);
      }
    } else if (disconnectTimer) {
      clearTimeout(disconnectTimer);
      disconnectTimer = null;
    }
  };

  const channel = conn.createDataChannel(CHANNEL_LABEL, { ordered: true });
  channel.binaryType = 'arraybuffer';
  dc = channel;
  channel.bufferedAmountLowThreshold = SEND_LOW_WATER_BYTES;
  channel.onopen = () => {
    if (dc !== channel) return;
    emit({ k: 'open' });
  };
  channel.onclose = () => {
    if (dc !== channel) return;
    reportClosed();
  };
  channel.onerror = () => {
    if (dc !== channel) return;
    reportClosed();
  };
  channel.onbufferedamountlow = () => {
    if (dc !== channel) return;
    try {
      drainSendQueue(channel);
    } catch {
      reportClosed();
      return;
    }
    reportBuffered();
  };
  channel.onmessage = (e) => {
    if (dc !== channel) return;
    if (e.data instanceof ArrayBuffer) {
      emit({ k: 'msg', data: new Uint8Array(e.data) });
    }
  };

  const offer = await conn.createOffer();
  if (pc !== conn) return;
  await conn.setLocalDescription(offer);
  if (pc !== conn) return;
  emit({ k: 'offer', sdp: offer.sdp ?? '' });
}

async function applyAnswer(sdp: string): Promise<void> {
  const conn = pc;
  if (!conn || remoteSet) return;
  await conn.setRemoteDescription({ type: 'answer', sdp });
  if (pc !== conn) return;
  remoteSet = true;
  const queued = pendingIce;
  pendingIce = [];
  for (const cand of queued) {
    try {
      await conn.addIceCandidate(cand);
    } catch {
      // 不正な候補は無視する
    }
  }
}

async function applyIce(init: RTCIceCandidateInit): Promise<void> {
  const conn = pc;
  if (!conn) return;
  if (!remoteSet) {
    // answer より先に届いた候補は、answer を反映してから追加する
    if (pendingIce.length < 64) pendingIce.push(init);
    return;
  }
  try {
    await conn.addIceCandidate(init);
  } catch {
    // 不正な候補は無視する
  }
}

ipcRenderer.on(CMD_CHANNEL, (_event, raw: unknown) => {
  const cmd = raw as Cmd;
  if (!cmd || typeof cmd !== 'object') return;
  switch (cmd.k) {
    case 'start':
      void start(cmd.iceServers).catch(() => reportClosed());
      break;
    case 'answer':
      void applyAnswer(cmd.sdp).catch(() => reportClosed());
      break;
    case 'ice':
      // 空の candidate は「収集の終わり」なので追加しない
      if (cmd.candidate) {
        void applyIce({
          candidate: cmd.candidate,
          sdpMid: cmd.sdpMid,
          sdpMLineIndex: cmd.sdpMLineIndex
        });
      }
      break;
    case 'send': {
      const channel = dc;
      if (!channel || channel.readyState !== 'open') break;
      try {
        enqueueSend(channel, toArrayBuffer(cmd.data));
        reportBuffered();
      } catch {
        reportClosed();
      }
      break;
    }
    case 'close':
      teardown();
      break;
  }
});
