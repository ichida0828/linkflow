import {
  isValidSeamlessCursorEvent,
  type SeamlessCursorEventCommand,
  type SeamlessCursorSide,
  type SeamlessCursorTriggerMode
} from './protocol';
import type { SeamlessCursorBackend, SeamlessCursorStatus } from './types';

export interface DisplayBounds {
  x: number;
  y: number;
  width: number;
  height: number;
}

export interface SeamlessCursorOverlayAdapter {
  show(side: SeamlessCursorSide): void;
  hide(): void;
  destroy?(): void;
}

export interface SeamlessCursorControllerOptions {
  enabled?: boolean;
  triggerMode?: SeamlessCursorTriggerMode;
  side?: SeamlessCursorSide;
  hotkey?: string;
  backend?: SeamlessCursorBackend;
  dwellMs?: number;
  overlayAdapter?: SeamlessCursorOverlayAdapter | null;
  preloadPath?: string;
  devServerUrl?: string;
  distHtmlPath?: string;
  onStateChange?: (status: SeamlessCursorStatus, reason?: string) => void;
  onEvent?: (command: SeamlessCursorEventCommand) => void;
  onExternalTrigger?: () => void;
}

export const DEFAULT_EDGE_DWELL_MS = 400;

interface ElectronWindowLike {
  isDestroyed(): boolean;
  close(): void;
  show(): void;
  moveTop?(): void;
  focus(): void;
  setAlwaysOnTop(flag: boolean, level?: string): void;
  setBounds(bounds: DisplayBounds, animate?: boolean): void;
  loadURL(url: string): Promise<void>;
  loadFile(filePath: string, options?: { query?: Record<string, string> }): Promise<void>;
  once(event: string, listener: (...args: unknown[]) => void): void;
  on(event: string, listener: (...args: unknown[]) => void): void;
  webContents: {
    on(
      event: string,
      listener: (event: { preventDefault(): void }, input: { type?: string; key?: string }) => void
    ): void;
  };
}

interface ElectronModuleLike {
  BrowserWindow: new (options: Record<string, unknown>) => ElectronWindowLike;
  screen: {
    getCursorScreenPoint(): { x: number; y: number };
    getDisplayNearestPoint(point: { x: number; y: number }): { bounds: DisplayBounds };
    getPrimaryDisplay(): { bounds: DisplayBounds };
  };
}

function resolveElectronModule(): ElectronModuleLike | null {
  try {
    if (!process.versions?.electron) return null;
    // eslint-disable-next-line @typescript-eslint/no-var-requires
    return require('electron') as ElectronModuleLike;
  } catch {
    return null;
  }
}

/**
 * Electron 環境向けの透過フルスクリーンオーバーレイアダプタ。
 * アクティブ中のマウス・ホイール・キー入力を捕捉し、Esc またはフォーカス喪失で即座に解除する。
 */
class ElectronSeamlessCursorOverlayAdapter implements SeamlessCursorOverlayAdapter {
  private win: ElectronWindowLike | null = null;
  private shownAt = 0;
  private readonly preloadPath: string;
  private readonly devServerUrl?: string;
  private readonly distHtmlPath: string;
  private readonly onEscapeOrBlur: (reason: string) => void;

  constructor(options: {
    preloadPath: string;
    devServerUrl?: string;
    distHtmlPath: string;
    onEscapeOrBlur: (reason: string) => void;
  }) {
    this.preloadPath = options.preloadPath;
    this.devServerUrl = options.devServerUrl;
    this.distHtmlPath = options.distHtmlPath;
    this.onEscapeOrBlur = options.onEscapeOrBlur;
  }

  show(side: SeamlessCursorSide): void {
    const electron = resolveElectronModule();
    if (!electron) return;

    this.shownAt = Date.now();
    const cursor = electron.screen.getCursorScreenPoint();
    const display = electron.screen.getDisplayNearestPoint(cursor);
    const bounds = display?.bounds ?? electron.screen.getPrimaryDisplay().bounds;

    if (this.win && !this.win.isDestroyed()) {
      this.win.setBounds(bounds, false);
      this.win.show();
      this.win.moveTop?.();
      this.win.focus();
      return;
    }

    const win = new electron.BrowserWindow({
      ...bounds,
      frame: false,
      transparent: true,
      alwaysOnTop: true,
      skipTaskbar: true,
      resizable: false,
      movable: false,
      minimizable: false,
      maximizable: false,
      focusable: true,
      hasShadow: false,
      show: false,
      webPreferences: {
        preload: this.preloadPath,
        contextIsolation: true,
        nodeIntegration: false
      }
    });

    win.setAlwaysOnTop(true, 'screen-saver');

    win.webContents.on('before-input-event', (event, input) => {
      if (input.type === 'keyDown' && (input.key === 'Escape' || input.key === 'Esc')) {
        event.preventDefault();
        this.onEscapeOrBlur('escape');
      }
    });

    win.on('blur', () => {
      if (Date.now() - this.shownAt < 800) {
        return;
      }
      this.onEscapeOrBlur('blur');
    });

    win.on('closed', () => {
      this.win = null;
    });

    if (this.devServerUrl) {
      const targetUrl = new URL(this.devServerUrl);
      targetUrl.searchParams.set('mode', 'seamless-cursor');
      targetUrl.searchParams.set('side', side);
      void win.loadURL(targetUrl.toString());
    } else {
      void win.loadFile(this.distHtmlPath, {
        query: { mode: 'seamless-cursor', side }
      });
    }

    win.once('ready-to-show', () => {
      if (!win.isDestroyed()) {
        this.shownAt = Date.now();
        win.show();
        win.moveTop?.();
        win.focus();
      }
    });

    this.win = win;
  }

  hide(): void {
    if (this.win && !this.win.isDestroyed()) {
      this.win.close();
    }
    this.win = null;
  }

  destroy(): void {
    this.hide();
  }
}

/**
 * Phase 4: PC からスマホへのシームレスカーソル状態・画面端発動・入力転送を管理するコントローラ。
 * Electron 依存を注入可能にし、Node / Vitest 環境でも純粋ロジックとして検証できる。
 */
export class SeamlessCursorController {
  private enabled: boolean;
  private triggerMode: SeamlessCursorTriggerMode;
  private side: SeamlessCursorSide;
  private hotkey: string;
  private backend: SeamlessCursorBackend;
  private readonly dwellMs: number;
  private readonly overlayAdapter: SeamlessCursorOverlayAdapter | null;
  private readonly onStateChange?: (status: SeamlessCursorStatus, reason?: string) => void;
  private readonly onEvent?: (command: SeamlessCursorEventCommand) => void;
  private readonly onExternalTrigger?: () => void;

  private active = false;
  private edgeDwellStartedAt: number | null = null;
  private pollingTimer: NodeJS.Timeout | null = null;

  constructor(options: SeamlessCursorControllerOptions = {}) {
    this.enabled = options.enabled ?? true;
    this.triggerMode = options.triggerMode ?? 'hotkey_only';
    this.side = options.side ?? 'right';
    this.hotkey = options.hotkey ?? 'CommandOrControl+Alt+Right';
    this.backend = options.backend ?? 'accessibility';
    this.dwellMs = options.dwellMs ?? DEFAULT_EDGE_DWELL_MS;
    this.onStateChange = options.onStateChange;
    this.onEvent = options.onEvent;
    this.onExternalTrigger = options.onExternalTrigger;

    if (options.overlayAdapter !== undefined) {
      this.overlayAdapter = options.overlayAdapter;
    } else if (options.preloadPath && options.distHtmlPath && resolveElectronModule()) {
      this.overlayAdapter = new ElectronSeamlessCursorOverlayAdapter({
        preloadPath: options.preloadPath,
        devServerUrl: options.devServerUrl,
        distHtmlPath: options.distHtmlPath,
        onEscapeOrBlur: (reason) => {
          this.exit(reason);
        }
      });
    } else {
      this.overlayAdapter = null;
    }
  }

  isActive(): boolean {
    return this.active;
  }

  getStatus(): SeamlessCursorStatus {
    return {
      enabled: this.enabled,
      active: this.active,
      triggerMode: this.triggerMode,
      side: this.side,
      hotkey: this.hotkey,
      backend: this.backend
    };
  }

  /**
   * シームレスカーソル操作モードへ入る。無効状態または既にアクティブなら false を返す。
   */
  enter(): boolean {
    if (!this.enabled || this.active) {
      return false;
    }
    this.edgeDwellStartedAt = null;
    if (this.backend === 'scrcpy_uhid' && this.onExternalTrigger) {
      this.onExternalTrigger();
      return true;
    }
    this.active = true;
    this.overlayAdapter?.show(this.side);
    this.onStateChange?.(this.getStatus(), 'enter');
    return true;
  }

  /**
   * シームレスカーソル操作モードを安全に解除する。
   */
  exit(reason = 'manual'): boolean {
    this.edgeDwellStartedAt = null;
    if (!this.active) {
      return false;
    }
    this.active = false;
    this.overlayAdapter?.hide();
    this.onStateChange?.(this.getStatus(), reason);
    return true;
  }

  /**
   * シームレスカーソル状態を切り替える。切り替え後のアクティブ状態を返す。
   */
  toggle(): boolean {
    if (this.active) {
      this.exit('toggle');
      return false;
    }
    return this.enter();
  }

  /**
   * 設定を反映する。無効化された場合はアクティブ中でも即座に解除する。
   */
  updateSettings(
    partial: Partial<{
      enabled: boolean;
      triggerMode: SeamlessCursorTriggerMode;
      side: SeamlessCursorSide;
      hotkey: string;
      backend: SeamlessCursorBackend;
    }>
  ): SeamlessCursorStatus {
    if (partial.enabled !== undefined) {
      this.enabled = partial.enabled;
    }
    if (partial.triggerMode !== undefined) {
      this.triggerMode = partial.triggerMode;
      this.edgeDwellStartedAt = null;
    }
    if (partial.side !== undefined) {
      this.side = partial.side;
      this.edgeDwellStartedAt = null;
    }
    if (partial.hotkey !== undefined) {
      this.hotkey = partial.hotkey.trim() || this.hotkey;
    }
    if (partial.backend !== undefined) {
      this.backend = partial.backend;
      if (this.backend === 'scrcpy_uhid' && this.active) {
        this.exit('backend_changed');
      }
    }

    if (!this.enabled && this.active) {
      this.exit('disabled');
    }

    return this.getStatus();
  }

  /**
   * アクティブ中に発生した操作イベントを検証してコールバックへ流す。
   */
  emitEvent(command: SeamlessCursorEventCommand): boolean {
    if (!this.active || !isValidSeamlessCursorEvent(command)) {
      return false;
    }
    this.onEvent?.(command);
    return true;
  }

  /**
   * キー入力を処理する。Esc で即終了し、Enter / Backspace を Android へ転送する。
   */
  handleKeyInput(keyName: string): boolean {
    if (!this.active) return false;
    if (keyName === 'Escape' || keyName === 'Esc') {
      return this.exit('escape');
    }
    if (keyName === 'Enter') {
      return this.emitEvent({ action: 'key', key: 'enter' });
    }
    if (keyName === 'Backspace') {
      return this.emitEvent({ action: 'key', key: 'backspace' });
    }
    return false;
  }

  /**
   * ポインタ座標サンプルを評価し、発動条件を満たせば enter() して true を返す。
   */
  handlePointerSample(
    x: number,
    y: number,
    bounds: DisplayBounds,
    nowMs = Date.now()
  ): boolean {
    if (!this.enabled || this.triggerMode === 'hotkey_only' || this.active) {
      this.edgeDwellStartedAt = null;
      return false;
    }

    if (
      !Number.isFinite(x) ||
      !Number.isFinite(y) ||
      bounds.width <= 0 ||
      bounds.height <= 0
    ) {
      this.edgeDwellStartedAt = null;
      return false;
    }

    const atEdge =
      this.side === 'right'
        ? x >= bounds.x + bounds.width - 2
        : x <= bounds.x + 1;

    if (!atEdge) {
      this.edgeDwellStartedAt = null;
      return false;
    }

    if (this.triggerMode === 'edge_instant') {
      return this.enter();
    }

    // edge_dwell: 継続滞在時間が dwellMs（既定 400ms）以上に達したら発動
    if (this.edgeDwellStartedAt === null) {
      this.edgeDwellStartedAt = nowMs;
      return false;
    }

    if (nowMs - this.edgeDwellStartedAt >= this.dwellMs) {
      this.edgeDwellStartedAt = null;
      return this.enter();
    }

    return false;
  }

  /**
   * Electron 実行時に画面端ポインタ滞在監視を開始する。
   */
  startEdgePolling(intervalMs = 100): void {
    if (this.pollingTimer) return;
    const electron = resolveElectronModule();
    if (!electron) return;

    this.pollingTimer = setInterval(() => {
      if (!this.enabled || this.triggerMode === 'hotkey_only' || this.active) {
        this.edgeDwellStartedAt = null;
        return;
      }
      try {
        const pt = electron.screen.getCursorScreenPoint();
        const display = electron.screen.getDisplayNearestPoint(pt);
        const bounds = display?.bounds ?? electron.screen.getPrimaryDisplay().bounds;
        this.handlePointerSample(pt.x, pt.y, bounds, Date.now());
      } catch {
        // 画面取得不可時はスキップ
      }
    }, intervalMs);
  }

  stopEdgePolling(): void {
    if (this.pollingTimer) {
      clearInterval(this.pollingTimer);
      this.pollingTimer = null;
    }
  }

  destroy(): void {
    this.stopEdgePolling();
    this.exit('destroy');
    this.overlayAdapter?.destroy?.();
  }
}
