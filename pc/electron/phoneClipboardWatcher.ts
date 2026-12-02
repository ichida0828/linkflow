import { ScrcpyUhidSession, type ScrcpyUhidSessionOptions } from './scrcpyUhidClient';

/** 監視に使う ADB 端末と実行ファイルの場所 */
export interface PhoneClipboardTarget {
  serial: string;
  adbCommand: string;
  scrcpyServerPath: string;
}

/** テストで差し替えられるよう、使う機能だけに絞ったセッションの形 */
export interface PhoneClipboardSessionLike {
  connect(): Promise<unknown>;
  disconnect(): Promise<void>;
  isConnected(): boolean;
}

export interface PhoneClipboardWatcherOptions {
  /** ADB でつながっている端末があれば、その情報を返す（なければ null） */
  resolveTarget: () => Promise<PhoneClipboardTarget | null>;
  /** 監視してよいか（ユニバーサルクリップボードが ON か） */
  isEnabled: () => boolean;
  /** スマホでコピーされた文字列 */
  onText: (text: string) => void;
  /** 監視状態が変わったとき（UI の表示更新用） */
  onActiveChanged?: (active: boolean) => void;
  /** 接続を確かめる間隔（既定 15 秒） */
  checkIntervalMs?: number;
  createSession?: (options: ScrcpyUhidSessionOptions) => PhoneClipboardSessionLike;
}

/**
 * ADB でつながっている間だけ、クリップボード監視専用の scrcpy-server を常駐させ、
 * スマホでコピーした文字列をすぐ PC へ渡す。
 * Android 10 以降は普通のアプリが裏でクリップボードを読めないが、scrcpy-server は
 * シェル権限で動くため、コピーした瞬間に変化を受け取れる。
 * 仮想マウス・キーボードは登録せず、画面も点けない。
 */
export class PhoneClipboardWatcher {
  private readonly options: PhoneClipboardWatcherOptions;
  private readonly createSession: (options: ScrcpyUhidSessionOptions) => PhoneClipboardSessionLike;
  private readonly checkIntervalMs: number;
  private timer: NodeJS.Timeout | null = null;
  private session: PhoneClipboardSessionLike | null = null;
  private busy = false;
  private active = false;
  private stopped = true;

  constructor(options: PhoneClipboardWatcherOptions) {
    this.options = options;
    this.checkIntervalMs = options.checkIntervalMs ?? 15_000;
    this.createSession = options.createSession ?? ((opts) => new ScrcpyUhidSession(opts));
  }

  /** いまスマホのコピーを即時に受け取れる状態か */
  isActive(): boolean {
    return this.active;
  }

  start(): void {
    if (!this.stopped) return;
    this.stopped = false;
    void this.check();
    this.timer = setInterval(() => {
      void this.check();
    }, this.checkIntervalMs);
  }

  async stop(): Promise<void> {
    this.stopped = true;
    if (this.timer) {
      clearInterval(this.timer);
      this.timer = null;
    }
    await this.closeSession();
  }

  /** 設定変更や ADB 接続の直後に呼ぶと、次の定期確認を待たずに反映する */
  async check(): Promise<void> {
    if (this.busy || this.stopped) return;
    this.busy = true;
    try {
      if (!this.options.isEnabled()) {
        await this.closeSession();
        return;
      }
      if (this.session && this.session.isConnected()) return;

      const target = await this.options.resolveTarget();
      if (!target || this.stopped || !this.options.isEnabled()) return;

      const session = this.createSession({
        serial: target.serial,
        adbCommand: target.adbCommand,
        scrcpyServerPath: target.scrcpyServerPath,
        createUhidDevices: false,
        powerOn: false,
        cleanup: false,
        onDeviceClipboard: (text) => this.options.onText(text),
        onDisconnected: () => {
          if (this.session === session) {
            this.session = null;
            this.setActive(false);
          }
        }
      });
      this.session = session;
      try {
        await session.connect();
        if (this.session === session) this.setActive(true);
      } catch {
        // 端末が見つからない・切れた等。次の定期確認でやり直す
        if (this.session === session) this.session = null;
        this.setActive(false);
      }
    } finally {
      this.busy = false;
    }
  }

  private async closeSession(): Promise<void> {
    const session = this.session;
    this.session = null;
    this.setActive(false);
    if (session) {
      try {
        await session.disconnect();
      } catch {
        // 片付けの失敗は無視
      }
    }
  }

  private setActive(active: boolean): void {
    if (this.active === active) return;
    this.active = active;
    this.options.onActiveChanged?.(active);
  }
}
