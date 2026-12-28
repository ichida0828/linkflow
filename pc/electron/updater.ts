import fs from 'node:fs';
import path from 'node:path';

/**
 * インストーラーで入れた LinkFlow の自動更新（Git 版は latest.yml、公開版は public.yml を見る）。
 * 1 日 1 回リリースを確認し、新しい版があれば裏でダウンロードして、
 * 「再起動して更新」を押したとき、またはアプリを終了したときに入れ替える。
 * Microsoft Store 用の MSIX は Store が更新するので動かさない。
 */

export type UpdatePhase =
  /** この起動方法では自動更新できない（MSIX・ソースから起動したとき） */
  | 'unsupported'
  | 'idle'
  | 'checking'
  | 'latest'
  | 'downloading'
  | 'ready'
  | 'error';

export interface UpdateState {
  phase: UpdatePhase;
  currentVersion: string;
  /** 見つかった新しい版 */
  version: string | null;
  /** ダウンロードの進み具合（0〜100） */
  percent: number | null;
  /** 失敗したときの案内 */
  message: string | null;
}

/** 実際に確認・ダウンロード・入れ替えをする部分（テストでは偽物に差し替える） */
export interface UpdateBackend {
  /** 新しい版があればその版。なければ null */
  check(): Promise<string | null>;
  download(onProgress: (percent: number) => void): Promise<void>;
  /** アプリを終了して入れ替え、新しい版を起動する */
  quitAndInstall(): void;
}

export interface UpdateManagerOptions {
  currentVersion: string;
  /** null のときは「対応していない」として何もしない */
  backend: UpdateBackend | null;
  isAutoCheckEnabled: () => boolean;
  /** 発表モード中（お知らせも更新も出さない） */
  isQuiet: () => boolean;
  /** ファイルの送受信中 */
  isBusy: () => boolean;
  onChanged: () => void;
  /** 入れ替える準備ができたことを知らせる（同じ版では 1 回だけ） */
  onReady: (version: string) => void;
  now?: () => number;
}

export const UPDATE_CHECK_INTERVAL_MS = 24 * 60 * 60 * 1000;
/** 確認に失敗したとき、次に試すまでの時間 */
export const UPDATE_RETRY_INTERVAL_MS = 60 * 60 * 1000;
const FIRST_TICK_MS = 60 * 1000;
const TICK_INTERVAL_MS = 10 * 60 * 1000;

export class UpdateManager {
  private state: UpdateState;
  private nextCheckAt = 0;
  private running: Promise<UpdateState> | null = null;
  private notifiedVersion: string | null = null;
  private firstTimer: NodeJS.Timeout | null = null;
  private timer: NodeJS.Timeout | null = null;
  private readonly now: () => number;

  constructor(private readonly options: UpdateManagerOptions) {
    this.now = options.now ?? Date.now;
    this.state = {
      phase: options.backend ? 'idle' : 'unsupported',
      currentVersion: options.currentVersion,
      version: null,
      percent: null,
      message: null
    };
  }

  getState(): UpdateState {
    return { ...this.state };
  }

  start(): void {
    if (!this.options.backend || this.timer) return;
    this.firstTimer = setTimeout(() => void this.tick(), FIRST_TICK_MS);
    this.timer = setInterval(() => void this.tick(), TICK_INTERVAL_MS);
  }

  stop(): void {
    if (this.firstTimer) clearTimeout(this.firstTimer);
    if (this.timer) clearInterval(this.timer);
    this.firstTimer = null;
    this.timer = null;
  }

  /** 定期の見回り。発表中・送受信中は何もせず、次の見回りに回す */
  async tick(): Promise<void> {
    if (!this.options.backend || this.options.isQuiet() || this.options.isBusy()) return;
    this.notifyIfReady();
    if (!this.options.isAutoCheckEnabled() || this.now() < this.nextCheckAt) return;
    await this.check();
  }

  /** 新しい版を確認し、あればダウンロードまで行う。すでに動いていれば、その結果を待つ */
  check(): Promise<UpdateState> {
    if (!this.options.backend) return Promise.resolve(this.getState());
    this.running ??= this.runCheck(this.options.backend).finally(() => {
      this.running = null;
    });
    return this.running;
  }

  /** 再起動して更新する。できないときは理由を投げる */
  install(): void {
    if (!this.options.backend || this.state.phase !== 'ready') {
      throw new Error('更新の準備ができていません');
    }
    if (this.options.isQuiet()) {
      throw new Error('発表モード中は更新できません。発表を終えてからお試しください');
    }
    if (this.options.isBusy()) {
      throw new Error('ファイルの送受信が終わってから更新してください');
    }
    this.options.backend.quitAndInstall();
  }

  private async runCheck(backend: UpdateBackend): Promise<UpdateState> {
    // 準備済みの版があるときは、確認に失敗しても「準備できている」表示を残す
    const readyVersion = this.state.phase === 'ready' ? this.state.version : null;
    if (!readyVersion) this.set({ phase: 'checking', version: null, percent: null, message: null });
    this.nextCheckAt = this.now() + UPDATE_CHECK_INTERVAL_MS;
    try {
      const version = await backend.check();
      if (readyVersion && (version === null || version === readyVersion)) return this.getState();
      if (version === null) {
        this.set({ phase: 'latest', version: null, percent: null, message: null });
        return this.getState();
      }
      this.set({ phase: 'downloading', version, percent: 0, message: null });
      await backend.download((percent) => {
        const next = Math.max(0, Math.min(100, Math.floor(percent)));
        // 1% 変わったときだけ画面へ知らせる
        if (this.state.phase === 'downloading' && next !== this.state.percent) this.set({ percent: next });
      });
      this.set({ phase: 'ready', version, percent: null, message: null });
      this.notifyIfReady();
    } catch (err) {
      this.nextCheckAt = this.now() + UPDATE_RETRY_INTERVAL_MS;
      if (!(readyVersion && this.state.phase === 'ready')) {
        this.set({ phase: 'error', percent: null, message: describeUpdateError(err) });
      }
    }
    return this.getState();
  }

  /** 発表中・送受信中なら知らせず、次の見回りでもう一度試す */
  private notifyIfReady(): void {
    const { phase, version } = this.state;
    if (phase !== 'ready' || !version || version === this.notifiedVersion) return;
    if (this.options.isQuiet() || this.options.isBusy()) return;
    this.notifiedVersion = version;
    this.options.onReady(version);
  }

  private set(partial: Partial<UpdateState>): void {
    this.state = { ...this.state, ...partial };
    this.options.onChanged();
  }
}

/** 失敗の理由を、画面に出す案内にする */
export function describeUpdateError(err: unknown): string {
  const code = (err as { code?: unknown } | null)?.code;
  if (code === 'ERR_CHECKSUM_MISMATCH') {
    return 'ダウンロードしたファイルが壊れていたため、更新しませんでした。あとでもう一度お試しください';
  }
  return '更新を確認できませんでした。インターネットにつながっているか確かめて、あとでもう一度お試しください';
}

/**
 * 自動更新できる起動方法か。インストーラーで入れたものだけが対象
 * （app-update.yml は、インストーラーを作るときに electron-builder が入れる）。
 */
export function canSelfUpdate(
  selfUpdateFeature: boolean,
  isPackaged: boolean,
  resourcesPath: string,
  exists: (filePath: string) => boolean = fs.existsSync
): boolean {
  return selfUpdateFeature && isPackaged && exists(path.join(resourcesPath, 'app-update.yml'));
}

/** electron-updater を使う本物。対応している起動方法のときだけ読み込む */
export function createElectronUpdaterBackend(): UpdateBackend {
  // eslint-disable-next-line @typescript-eslint/no-var-requires
  const { autoUpdater } = require('electron-updater') as typeof import('electron-updater');
  autoUpdater.logger = null;
  autoUpdater.autoDownload = false;
  autoUpdater.autoInstallOnAppQuit = true;
  // 失敗は check() / download() の戻りで受け取る。聞き手がいないとアプリごと落ちるので空の受け手を置く
  autoUpdater.on('error', () => undefined);
  return {
    async check() {
      const result = await autoUpdater.checkForUpdates();
      return result?.isUpdateAvailable ? result.updateInfo.version : null;
    },
    async download(onProgress) {
      const listener = (info: { percent: number }) => onProgress(info.percent);
      autoUpdater.on('download-progress', listener);
      try {
        await autoUpdater.downloadUpdate();
      } finally {
        autoUpdater.off('download-progress', listener);
      }
    },
    quitAndInstall() {
      // 確認画面は出さずに入れ替え、終わったら新しい版を起動する
      autoUpdater.quitAndInstall(true, true);
    }
  };
}
