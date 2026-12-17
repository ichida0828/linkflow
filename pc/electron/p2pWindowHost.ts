import path from 'node:path';
import { BrowserWindow, ipcMain, type IpcMainEvent } from 'electron';
import { P2P_ICE_SERVERS, type P2pSignalOut } from './p2pFraming';
import type { P2pHost, P2pHostEvents } from './p2pLink';

const CMD_CHANNEL = 'linkflow:p2p:cmd';
const EVT_CHANNEL = 'linkflow:p2p:evt';

/** 非表示ウィンドウへ出す、中身のない空ページ（外部へは何も読みに行かない） */
const BLANK_PAGE_URL = 'data:text/html;charset=utf-8,<title>linkflow-p2p</title>';

/** preload（P2P 用）のパス。main.js と同じフォルダに tsc で出力される */
export function resolveP2pPreloadPath(): string {
  return path.resolve(__dirname, 'p2pPreload.js');
}

interface WindowEvent {
  k?: unknown;
  sdp?: unknown;
  candidate?: unknown;
  sdpMid?: unknown;
  sdpMLineIndex?: unknown;
  data?: unknown;
  n?: unknown;
}

/**
 * 端末 1 台ぶんの P2P を動かす非表示の BrowserWindow（P2P を使う間だけ作る）。
 * メインウィンドウとは独立で、nodeIntegration なし・contextIsolation あり・専用 preload。
 * 追加のネイティブ依存はなく、Chromium の RTCPeerConnection をそのまま使う。
 * SDP・ICE 候補（IP を含む）は転送するだけで、保存もログ出力もしない。
 */
export class P2pWindowHost implements P2pHost {
  private win: BrowserWindow | null = null;
  private ready = false;
  private closed = false;
  private pendingCmds: Array<Record<string, unknown>> = [];
  private lastBuffered = 0;
  private readonly onEvt: (event: IpcMainEvent, raw: unknown) => void;

  constructor(private readonly events: P2pHostEvents) {
    this.onEvt = (event, raw) => {
      if (!this.win || this.win.isDestroyed() || event.sender.id !== this.win.webContents.id) return;
      this.handleWindowEvent(raw as WindowEvent);
    };
  }

  start(): void {
    if (this.win || this.closed) return;
    ipcMain.on(EVT_CHANNEL, this.onEvt);

    const win = new BrowserWindow({
      show: false,
      width: 320,
      height: 240,
      skipTaskbar: true,
      focusable: false,
      webPreferences: {
        preload: resolveP2pPreloadPath(),
        nodeIntegration: false,
        contextIsolation: true,
        sandbox: true,
        // メモリ上だけのセッション（メインウィンドウの設定・Cookie と分ける）
        partition: 'linkflow-p2p',
        // 隠れていても RTCPeerConnection のタイマーを止めない
        backgroundThrottling: false,
        spellcheck: false
      }
    });
    this.win = win;

    const wc = win.webContents;
    wc.setWindowOpenHandler(() => ({ action: 'deny' }));
    wc.on('will-navigate', (e) => e.preventDefault());
    wc.session.setPermissionRequestHandler((_wc, _permission, callback) => callback(false));
    wc.on('did-finish-load', () => {
      if (this.win !== win || win.isDestroyed()) return;
      this.ready = true;
      const queued = this.pendingCmds;
      this.pendingCmds = [];
      for (const cmd of queued) this.post(cmd);
    });
    wc.on('render-process-gone', () => this.events.onClosed());
    win.on('closed', () => {
      if (this.win === win) this.win = null;
    });

    this.pendingCmds.push({ k: 'start', iceServers: P2P_ICE_SERVERS.map((s) => ({ urls: s.urls })) });
    void win.loadURL(BLANK_PAGE_URL).catch(() => this.events.onClosed());
  }

  signal(
    msg:
      | { t: 'answer'; sdp: string }
      | { t: 'ice'; candidate: string; sdpMid: string | null; sdpMLineIndex: number | null }
  ): void {
    if (msg.t === 'answer') {
      this.post({ k: 'answer', sdp: msg.sdp });
    } else {
      this.post({
        k: 'ice',
        candidate: msg.candidate,
        sdpMid: msg.sdpMid,
        sdpMLineIndex: msg.sdpMLineIndex
      });
    }
  }

  send(data: Buffer): boolean {
    if (!this.win || this.win.isDestroyed() || !this.ready) return false;
    // 構造化複製で渡すため、Buffer ではなく Uint8Array にする
    this.post({ k: 'send', data: new Uint8Array(data.buffer, data.byteOffset, data.byteLength) });
    return true;
  }

  bufferedAmount(): number {
    return this.lastBuffered;
  }

  close(): void {
    if (this.closed) return;
    this.closed = true;
    ipcMain.off(EVT_CHANNEL, this.onEvt);
    const win = this.win;
    this.win = null;
    this.pendingCmds = [];
    if (win && !win.isDestroyed()) {
      try {
        if (this.ready) win.webContents.send(CMD_CHANNEL, { k: 'close' });
      } catch {
        // 送れなくても窓を壊すので問題ない
      }
      win.destroy();
    }
  }

  private post(cmd: Record<string, unknown>): void {
    const win = this.win;
    if (!win || win.isDestroyed()) return;
    if (!this.ready) {
      this.pendingCmds.push(cmd);
      return;
    }
    try {
      win.webContents.send(CMD_CHANNEL, cmd);
    } catch {
      // 窓が壊れかけているときの送信失敗は、render-process-gone 側で処理される
    }
  }

  private handleWindowEvent(evt: WindowEvent): void {
    if (!evt || typeof evt !== 'object') return;
    switch (evt.k) {
      case 'offer':
        if (typeof evt.sdp === 'string' && evt.sdp) {
          this.events.onSignal({ t: 'offer', sdp: evt.sdp } satisfies P2pSignalOut);
        }
        break;
      case 'ice':
        if (typeof evt.candidate === 'string') {
          this.events.onSignal({
            t: 'ice',
            candidate: evt.candidate,
            sdpMid: typeof evt.sdpMid === 'string' ? evt.sdpMid : null,
            sdpMLineIndex: typeof evt.sdpMLineIndex === 'number' ? evt.sdpMLineIndex : null
          });
        }
        break;
      case 'open':
        this.events.onOpen();
        break;
      case 'closed':
        this.events.onClosed();
        break;
      case 'msg': {
        const d = evt.data;
        if (d instanceof Uint8Array) {
          this.events.onMessage(Buffer.from(d.buffer, d.byteOffset, d.byteLength));
        }
        break;
      }
      case 'buffered':
        if (typeof evt.n === 'number' && Number.isFinite(evt.n)) this.lastBuffered = evt.n;
        break;
    }
  }
}
