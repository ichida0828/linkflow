import {
  buildP2pSignal,
  P2pReassembler,
  parseP2pSignal,
  splitP2pFrame,
  type P2pSignalOut
} from './p2pFraming';

/** DataChannel が開くまで待つ時間（これを過ぎたらあきらめて中継のまま） */
export const P2P_OPEN_TIMEOUT_MS = 10_000;
/** 失敗したあと、同じ端末で次に試すまで空ける時間（中継につなぎ直したときは除く） */
export const P2P_RETRY_BACKOFF_MS = 5 * 60 * 1000;
/** 画面フレームを送るとき、送信待ちがこれを超えていたら捨てる */
export const P2P_SCREEN_MAX_BUFFERED_BYTES = 512 * 1024;

/** P2P の実体（非表示ウィンドウ内の RTCPeerConnection）へ main から頼む窓口 */
export interface P2pHost {
  /** offer を作り、シグナリング（onSignal）で返し始める */
  start(): void;
  /** 相手（Android）から届いた answer / ice を渡す */
  signal(msg: { t: 'answer'; sdp: string } | { t: 'ice'; candidate: string; sdpMid: string | null; sdpMLineIndex: number | null }): void;
  /** DataChannel の 1 メッセージを送る。送れなければ false */
  send(data: Buffer): boolean;
  /** DataChannel の送信待ちバイト数（不明なら 0） */
  bufferedAmount(): number;
  close(): void;
}

/** P2P の実体から main へ届くイベント */
export interface P2pHostEvents {
  onSignal: (signal: P2pSignalOut) => void;
  onOpen: () => void;
  /** つながらなかった・切れた（原因は区別しない） */
  onClosed: () => void;
  onMessage: (data: Buffer) => void;
}

export interface P2pLinkOptions {
  createHost: (events: P2pHostEvents) => P2pHost;
  /** 中継経由でシグナリングを送る。送れなければ false */
  sendSignal: (payload: Buffer) => boolean;
  /** P2P で受け取った内部多重化フレームを渡す */
  onFrame: (frame: Buffer) => void;
  /** P2P が開いた・閉じた */
  onOpenChanged: (open: boolean) => void;
  openTimeoutMs?: number;
  retryBackoffMs?: number;
}

export type P2pPhase = 'idle' | 'connecting' | 'open';

/**
 * 端末 1 台ぶんの P2P の状態遷移（idle → connecting → open → idle）。
 * - Android の `p2p_hello` で PC が offer 側として始める
 * - 10 秒以内に開かなければ閉じて、5 分間は再試行しない（中継につなぎ直したら解除）
 * - 同じ Wi-Fi・テザリングで直結したら閉じる
 * - SDP・ICE 候補（IP を含む）は保存・記録しない
 */
export class P2pLink {
  private phase: P2pPhase = 'idle';
  private host: P2pHost | null = null;
  private openTimer: ReturnType<typeof setTimeout> | null = null;
  private retryAfter = 0;
  private disposed = false;
  private readonly reassembler = new P2pReassembler();
  private readonly openTimeoutMs: number;
  private readonly retryBackoffMs: number;

  constructor(private readonly options: P2pLinkOptions) {
    this.openTimeoutMs = options.openTimeoutMs ?? P2P_OPEN_TIMEOUT_MS;
    this.retryBackoffMs = options.retryBackoffMs ?? P2P_RETRY_BACKOFF_MS;
  }

  getPhase(): P2pPhase {
    return this.phase;
  }

  isOpen(): boolean {
    return this.phase === 'open';
  }

  /** 再試行を待っている間か */
  isInBackoff(now = Date.now()): boolean {
    return now < this.retryAfter;
  }

  /** 中継につなぎ直したので、待ち時間を解除する */
  onRelayReconnected(): void {
    this.retryAfter = 0;
  }

  /** 中継から届いたシグナリング（0x20 のペイロード）を処理する */
  handleSignal(payload: Buffer): void {
    if (this.disposed) return;
    const signal = parseP2pSignal(payload);
    if (!signal) return;

    switch (signal.t) {
      case 'p2p_hello':
        this.handleHello();
        break;
      case 'answer':
      case 'ice':
        if (this.phase === 'connecting' || (this.phase === 'open' && signal.t === 'ice')) {
          this.host?.signal(signal);
        }
        break;
      case 'close':
        if (this.phase !== 'idle') {
          // つなぐ途中で相手が閉じたときは失敗とみなして待ち時間を置く
          this.teardown({ notifyPeer: false, backoff: this.phase === 'connecting' });
        }
        break;
    }
  }

  /** 内部多重化フレームを P2P で送る。送れなければ false（呼び出し側は中継を使う） */
  send(frame: Buffer): boolean {
    if (this.phase !== 'open' || !this.host) return false;
    try {
      for (const part of splitP2pFrame(frame)) {
        if (!this.host.send(part)) {
          // 途中で止まると相手の再構成が壊れるので、この P2P は閉じて中継に戻す
          this.teardown({ notifyPeer: true, backoff: false });
          return false;
        }
      }
      return true;
    } catch {
      return false;
    }
  }

  bufferedAmount(): number {
    return this.host?.bufferedAmount() ?? 0;
  }

  /** 同じ Wi-Fi・テザリングで直結したので閉じる（待ち時間は置かない） */
  closeForDirect(): void {
    if (this.phase === 'idle') return;
    this.teardown({ notifyPeer: true, backoff: false });
  }

  /** 中継が切れた・止めたので閉じる（シグナリングは送れない） */
  closeForRelayDown(): void {
    if (this.phase === 'idle') return;
    this.teardown({ notifyPeer: false, backoff: false });
  }

  dispose(): void {
    if (this.disposed) return;
    this.teardown({ notifyPeer: false, backoff: false });
    this.disposed = true;
  }

  // ---- 内部 ----

  private handleHello(): void {
    if (this.isInBackoff()) return;
    if (this.phase !== 'idle') {
      // 相手がやり直したいという合図。いまの試行は捨てて、新しく始める
      this.teardown({ notifyPeer: false, backoff: false });
    }
    this.startAttempt();
  }

  private startAttempt(): void {
    const host = this.options.createHost({
      onSignal: (signal) => {
        if (this.host !== host) return;
        this.options.sendSignal(buildP2pSignal(signal));
      },
      onOpen: () => {
        if (this.host !== host || this.phase !== 'connecting') return;
        this.clearOpenTimer();
        this.phase = 'open';
        this.options.onOpenChanged(true);
      },
      onClosed: () => {
        if (this.host !== host) return;
        // 開いたあとに切れたなら待ち時間なしですぐ中継へ。つなぐ途中の失敗は待ち時間を置く
        this.teardown({ notifyPeer: true, backoff: this.phase === 'connecting' });
      },
      onMessage: (data) => {
        if (this.host !== host || this.phase !== 'open') return;
        const frame = this.reassembler.push(data);
        if (frame) this.options.onFrame(frame);
      }
    });
    this.host = host;
    this.phase = 'connecting';
    this.reassembler.reset();
    this.openTimer = setTimeout(() => {
      this.openTimer = null;
      if (this.host === host && this.phase === 'connecting') {
        this.teardown({ notifyPeer: true, backoff: true });
      }
    }, this.openTimeoutMs);
    try {
      host.start();
    } catch {
      this.teardown({ notifyPeer: true, backoff: true });
    }
  }

  private clearOpenTimer(): void {
    if (this.openTimer) {
      clearTimeout(this.openTimer);
      this.openTimer = null;
    }
  }

  private teardown(opts: { notifyPeer: boolean; backoff: boolean }): void {
    const wasOpen = this.phase === 'open';
    const host = this.host;
    this.clearOpenTimer();
    this.host = null;
    this.phase = 'idle';
    this.reassembler.reset();
    if (opts.backoff) {
      this.retryAfter = Date.now() + this.retryBackoffMs;
    }
    try {
      host?.close();
    } catch {
      // 閉じるときのエラーは無視
    }
    if (opts.notifyPeer && host) {
      this.options.sendSignal(buildP2pSignal({ t: 'close' }));
    }
    if (wasOpen) {
      this.options.onOpenChanged(false);
    }
  }
}
