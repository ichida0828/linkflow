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
  /** 初回・接続中の再確認間隔（既定 15 秒） */
  checkIntervalMs?: number;
  /** ADB 未接続時の指数バックオフ上限（既定 120 秒） */
  maxCheckIntervalMs?: number;
  createSession?: (options: ScrcpyUhidSessionOptions) => PhoneClipboardSessionLike;
}

const DEFAULT_CHECK_INTERVAL_MS = 15_000;
const DEFAULT_MAX_CHECK_INTERVAL_MS = 120_000;

/**
 * ADB でつながっている間だけ、クリップボード監視専用の scrcpy-server を常駐させ、
 * スマホでコピーした文字列をすぐ PC へ渡す。
 * Android 10 以降は普通のアプリが裏でクリップボードを読めないが、scrcpy-server は
 * シェル権限で動くため、コピーした瞬間に変化を受け取れる。
 * 仮想マウス・キーボードは登録せず、画面も点けない。
 * ADB 未接続時は確認間隔を指数バックオフ（15s → 30s → 60s → 120s）し、adb.exe 起動負荷を抑える。
 */
export class PhoneClipboardWatcher {
  private readonly options: PhoneClipboardWatcherOptions;
  private readonly createSession: (options: ScrcpyUhidSessionOptions) => PhoneClipboardSessionLike;
  private readonly checkIntervalMs: number;
  private readonly maxCheckIntervalMs: number;
  private currentIntervalMs: number;
  private timer: NodeJS.Timeout | null = null;
  private session: PhoneClipboardSessionLike | null = null;
  private busy = false;
  private active = false;
  private stopped = true;

  constructor(options: PhoneClipboardWatcherOptions) {
    this.options = options;
    this.checkIntervalMs = Math.max(100, options.checkIntervalMs ?? DEFAULT_CHECK_INTERVAL_MS);
    this.maxCheckIntervalMs = Math.max(
      this.checkIntervalMs,
      options.maxCheckIntervalMs ?? DEFAULT_MAX_CHECK_INTERVAL_MS
    );
    this.currentIntervalMs = this.checkIntervalMs;
    this.createSession = options.createSession ?? ((opts) => new ScrcpyUhidSession(opts));
  }

  /** いまスマホのコピーを即時に受け取れる状態か */
  isActive(): boolean {
    return this.active;
  }

  /** 現在の次回確認予定間隔（ms・主にテスト用） */
  getCurrentCheckIntervalMs(): number {
    return this.currentIntervalMs;
  }

  private clearTimer(): void {
    if (this.timer) {
      clearTimeout(this.timer);
      this.timer = null;
    }
  }

  private scheduleNext(): void {
    if (this.stopped) return;
    this.clearTimer();
    this.timer = setTimeout(() => {
      this.timer = null;
      void this.check(true);
    }, this.currentIntervalMs);
  }

  start(): void {
    if (!this.stopped) return;
    this.stopped = false;
    this.currentIntervalMs = this.checkIntervalMs;
    void this.check(true);
  }

  async stop(): Promise<void> {
    this.stopped = true;
    this.clearTimer();
    await this.closeSession();
  }

  /**
   * 設定変更や ADB 接続の直後に呼ぶと、次の定期確認を待たずに反映する。
   * 未接続が続く間は指数バックオフで再確認間隔を伸ばし、接続成立または手動チェックで戻す。
   */
  async check(fromScheduler = false): Promise<void> {
    if (this.busy || this.stopped) return;
    this.busy = true;
    if (!fromScheduler) {
      this.currentIntervalMs = this.checkIntervalMs;
    }
    try {
      if (!this.options.isEnabled()) {
        await this.closeSession();
        this.currentIntervalMs = this.checkIntervalMs;
        return;
      }
      if (this.session && this.session.isConnected()) {
        this.currentIntervalMs = this.checkIntervalMs;
        this.clearTimer();
        return;
      }

      const target = await this.options.resolveTarget();
      if (!target || this.stopped || !this.options.isEnabled()) {
        if (this.options.isEnabled() && !this.stopped) {
          this.currentIntervalMs = Math.min(this.maxCheckIntervalMs, this.currentIntervalMs * 2);
        }
        return;
      }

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
            if (!this.stopped && this.options.isEnabled() && !this.busy) {
              this.scheduleNext();
            }
          }
        }
      });
      this.session = session;
      try {
        await session.connect();
        if (this.session === session) {
          this.setActive(true);
          this.currentIntervalMs = this.checkIntervalMs;
          this.clearTimer();
        }
      } catch {
        // 端末が見つからない・切れた等。指数バックオフして次の定期確認でやり直す
        if (this.session === session) this.session = null;
        this.setActive(false);
        this.currentIntervalMs = Math.min(this.maxCheckIntervalMs, this.currentIntervalMs * 2);
      }
    } finally {
      this.busy = false;
      if (!(this.session && this.session.isConnected())) {
        this.scheduleNext();
      }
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
