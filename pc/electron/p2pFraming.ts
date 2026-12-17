/**
 * WebRTC P2P（docs/protocol.md 13 節）の純粋な部品。
 * - DataChannel 上の分割（`[1B 区切り][本体 最大 60 KiB]`）と再構成
 * - シグナリング（内部多重化フレーム 0x20 の JSON）の解析と組み立て
 * Electron・ネットワークには依存しない（テストしやすいよう分けている）。
 */

/** 区切りバイト: 単独 */
export const P2P_SEG_WHOLE = 0x00;
/** 区切りバイト: 最初 */
export const P2P_SEG_FIRST = 0x01;
/** 区切りバイト: 途中 */
export const P2P_SEG_MIDDLE = 0x02;
/** 区切りバイト: 最後 */
export const P2P_SEG_LAST = 0x03;

/** 1 メッセージの本体の最大サイズ（60 KiB。区切りの 1 バイトは含まない） */
export const P2P_MAX_SEGMENT_BYTES = 60 * 1024;
/** 再構成した 1 フレームの上限（4 MiB） */
export const P2P_MAX_FRAME_BYTES = 4 * 1024 * 1024;

/**
 * 内部多重化フレーム 1 つを、DataChannel の 1 メッセージ以下の断片へ分ける。
 * 返す各バッファは `[区切り][本体]`。空フレームも単独 1 メッセージにする。
 * 上限（4 MiB）を超えるフレームは分割せず例外にする（受信側が捨てるため）。
 */
export function splitP2pFrame(frame: Buffer, maxSegmentBytes = P2P_MAX_SEGMENT_BYTES): Buffer[] {
  if (frame.length > P2P_MAX_FRAME_BYTES) {
    throw new Error('P2P で送るフレームが上限（4 MiB）を超えています。');
  }
  if (frame.length <= maxSegmentBytes) {
    const out = Buffer.allocUnsafe(1 + frame.length);
    out[0] = P2P_SEG_WHOLE;
    frame.copy(out, 1);
    return [out];
  }
  const parts: Buffer[] = [];
  for (let offset = 0; offset < frame.length; offset += maxSegmentBytes) {
    const end = Math.min(frame.length, offset + maxSegmentBytes);
    const body = frame.subarray(offset, end);
    const out = Buffer.allocUnsafe(1 + body.length);
    out[0] = offset === 0 ? P2P_SEG_FIRST : end >= frame.length ? P2P_SEG_LAST : P2P_SEG_MIDDLE;
    body.copy(out, 1);
    parts.push(out);
  }
  return parts;
}

/**
 * 受信した DataChannel メッセージをつなぎ合わせて、内部多重化フレームへ戻す。
 * 不正（順序の食い違い・上限超え・未知の区切り）なときは途中経過を捨てて null を返す。
 * DataChannel は ordered・reliable なので、食い違いは相手のバグか悪意として扱う。
 */
export class P2pReassembler {
  private chunks: Buffer[] = [];
  private total = 0;
  private assembling = false;

  constructor(private readonly maxFrameBytes = P2P_MAX_FRAME_BYTES) {}

  /** 途中経過があるか */
  isAssembling(): boolean {
    return this.assembling;
  }

  reset(): void {
    this.chunks = [];
    this.total = 0;
    this.assembling = false;
  }

  /** 1 メッセージを渡す。1 フレームが完成したらそれを返す */
  push(message: Buffer): Buffer | null {
    if (message.length < 1) return null;
    const marker = message[0];
    const body = message.subarray(1);

    switch (marker) {
      case P2P_SEG_WHOLE: {
        // 組み立て途中に単独が来るのは不正。途中経過は捨て、単独フレームは受理する
        this.reset();
        if (body.length > this.maxFrameBytes) return null;
        return Buffer.from(body);
      }
      case P2P_SEG_FIRST: {
        this.reset();
        if (body.length > this.maxFrameBytes) return null;
        this.assembling = true;
        this.chunks.push(Buffer.from(body));
        this.total = body.length;
        return null;
      }
      case P2P_SEG_MIDDLE:
      case P2P_SEG_LAST: {
        if (!this.assembling) return null;
        this.total += body.length;
        if (this.total > this.maxFrameBytes) {
          this.reset();
          return null;
        }
        this.chunks.push(Buffer.from(body));
        if (marker === P2P_SEG_MIDDLE) return null;
        const out = Buffer.concat(this.chunks, this.total);
        this.reset();
        return out;
      }
      default:
        this.reset();
        return null;
    }
  }
}

// ---- シグナリング（内部多重化フレーム 0x20 の JSON）----

/** シグナリング JSON の最大サイズ（SDP は数 KiB。余裕を見て 64 KiB） */
export const P2P_SIGNAL_MAX_BYTES = 64 * 1024;

export type P2pSignalIn =
  | { t: 'p2p_hello'; v: 1 }
  | { t: 'answer'; sdp: string }
  | { t: 'ice'; candidate: string; sdpMid: string | null; sdpMLineIndex: number | null }
  | { t: 'close' };

export type P2pSignalOut =
  | { t: 'offer'; sdp: string }
  | { t: 'ice'; candidate: string; sdpMid: string | null; sdpMLineIndex: number | null }
  | { t: 'close' };

/**
 * 受信したシグナリング（0x20 のペイロード）を解析する。
 * 形式が合わない・未知の種類・未知のバージョンは null（無視）。SDP・候補の中身は記録しない。
 * PC は offer 側なので、受け付けるのは p2p_hello / answer / ice / close。
 */
export function parseP2pSignal(payload: Buffer): P2pSignalIn | null {
  if (payload.length === 0 || payload.length > P2P_SIGNAL_MAX_BYTES) return null;
  let parsed: unknown;
  try {
    parsed = JSON.parse(payload.toString('utf8'));
  } catch {
    return null;
  }
  if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return null;
  const obj = parsed as Record<string, unknown>;

  switch (obj.t) {
    case 'p2p_hello':
      return obj.v === 1 ? { t: 'p2p_hello', v: 1 } : null;
    case 'answer':
      return typeof obj.sdp === 'string' && obj.sdp.length > 0 ? { t: 'answer', sdp: obj.sdp } : null;
    case 'ice': {
      // 空文字の candidate は「候補の収集が終わった」合図として許す
      if (typeof obj.candidate !== 'string') return null;
      const sdpMid = typeof obj.sdpMid === 'string' ? obj.sdpMid : null;
      const idx = obj.sdpMLineIndex;
      const sdpMLineIndex =
        typeof idx === 'number' && Number.isInteger(idx) && idx >= 0 && idx < 256 ? idx : null;
      return { t: 'ice', candidate: obj.candidate, sdpMid, sdpMLineIndex };
    }
    case 'close':
      return { t: 'close' };
    default:
      return null;
  }
}

/** 送るシグナリングを JSON のバイト列にする */
export function buildP2pSignal(signal: P2pSignalOut): Buffer {
  return Buffer.from(JSON.stringify(signal), 'utf8');
}

/** STUN サーバー（TURN は使わない） */
export const P2P_ICE_SERVERS: ReadonlyArray<{ urls: string }> = [
  { urls: 'stun:stun.cloudflare.com:3478' },
  { urls: 'stun:stun.l.google.com:19302' }
];

/** DataChannel のラベル */
export const P2P_CHANNEL_LABEL = 'linkflow';
