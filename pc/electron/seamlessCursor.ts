import {
  isValidSeamlessCursorEvent,
  type SeamlessCursorEventCommand,
  type SeamlessCursorSide,
  type SeamlessCursorTriggerMode
} from './protocol';
import {
  PhoneCursorTracker,
  ScrcpyUhidSession,
  type ScrcpyUhidSessionOptions
} from './scrcpyUhidClient';
import type { AppSettings, SeamlessCursorBackend, SeamlessCursorStatus } from './types';
import { Win32EdgeHookManager, type Win32HookEvent } from './win32EdgeHook';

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

export interface CursorShieldAdapter {
  showAtPhysicalPoint(anchorX: number, anchorY: number, side: SeamlessCursorSide): void;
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
  onStateChange?: (status: SeamlessCursorStatus, reason?: string) => void;
  onEvent?: (command: SeamlessCursorEventCommand) => void;
  onExternalTrigger?: () => void;
}

export const DEFAULT_EDGE_DWELL_MS = 400;

interface ElectronWindowLike {
  isDestroyed(): boolean;
  close(): void;
  hide(): void;
  show(): void;
  showInactive?(): void;
  moveTop?(): void;
  setAlwaysOnTop(flag: boolean, level?: string): void;
  setBounds(bounds: DisplayBounds, animate?: boolean): void;
  loadURL(url: string): Promise<void>;
  loadFile(filePath: string, options?: { query?: Record<string, string> }): Promise<void>;
  once(event: string, listener: (...args: unknown[]) => void): void;
  on(event: string, listener: (...args: unknown[]) => void): void;
}

interface ElectronModuleLike {
  BrowserWindow: new (options: Record<string, unknown>) => ElectronWindowLike;
  screen: {
    getCursorScreenPoint(): { x: number; y: number };
    getDisplayNearestPoint(point: { x: number; y: number }): { bounds: DisplayBounds };
    getPrimaryDisplay(): { bounds: DisplayBounds };
    screenToDipPoint?(point: { x: number; y: number }): { x: number; y: number };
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
 * Electron 環境向けの最小透過カーソル隠しシールド（64x64・非フォーカス奪取・cursor: none）。
 * OS のグローバルカーソル形状を変更しないため、万一終了しても PC カーソルが消えることはない。
 */
class ElectronCursorShieldAdapter implements CursorShieldAdapter {
  private win: ElectronWindowLike | null = null;
  private ready = false;
  private pendingBounds: DisplayBounds | null = null;
  private visible = false;
  private readonly preloadPath: string;
  private readonly devServerUrl?: string;
  private readonly distHtmlPath: string;

  constructor(options: { preloadPath: string; devServerUrl?: string; distHtmlPath: string }) {
    this.preloadPath = options.preloadPath;
    this.devServerUrl = options.devServerUrl;
    this.distHtmlPath = options.distHtmlPath;
  }

  private toShieldBounds(anchorX: number, anchorY: number, electron: ElectronModuleLike): DisplayBounds {
    const dip = electron.screen.screenToDipPoint
      ? electron.screen.screenToDipPoint({ x: anchorX, y: anchorY })
      : { x: anchorX, y: anchorY };
    return {
      x: Math.round(dip.x - 32),
      y: Math.round(dip.y - 32),
      width: 64,
      height: 64
    };
  }

  showAtPhysicalPoint(anchorX: number, anchorY: number, side: SeamlessCursorSide): void {
    const electron = resolveElectronModule();
    if (!electron) return;

    const bounds = this.toShieldBounds(anchorX, anchorY, electron);
    this.visible = true;
    this.pendingBounds = bounds;

    if (this.win && !this.win.isDestroyed()) {
      this.win.setBounds(bounds, false);
      if (this.ready) {
        if (this.win.showInactive) {
          this.win.showInactive();
        } else {
          this.win.show();
        }
        this.win.moveTop?.();
      }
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
      focusable: false,
      hasShadow: false,
      show: false,
      webPreferences: {
        preload: this.preloadPath,
        contextIsolation: true,
        nodeIntegration: false
      }
    });

    win.setAlwaysOnTop(true, 'screen-saver');

    win.on('closed', () => {
      if (this.win === win) {
        this.win = null;
        this.ready = false;
      }
    });

    win.once('ready-to-show', () => {
      if (win.isDestroyed()) return;
      this.ready = true;
      if (!this.visible) return;
      if (this.pendingBounds) {
        win.setBounds(this.pendingBounds, false);
      }
      if (win.showInactive) {
        win.showInactive();
      } else {
        win.show();
      }
      win.moveTop?.();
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

    this.win = win;
  }

  hide(): void {
    this.visible = false;
    this.pendingBounds = null;
    if (this.win && !this.win.isDestroyed()) {
      try {
        this.win.hide();
      } catch {
        // ignore
      }
    }
  }

  destroy(): void {
    this.visible = false;
    this.pendingBounds = null;
    this.ready = false;
    if (this.win && !this.win.isDestroyed()) {
      try {
        this.win.close();
      } catch {
        // ignore
      }
    }
    this.win = null;
  }
}

export interface UhidSessionLike {
  isConnected(): boolean;
  getSerial(): string;
  getDisplaySize(): { width: number; height: number };
  connect(): Promise<{ width: number; height: number }>;
  sendMouseDelta(dx: number, dy: number): void;
  setMouseButton(button: 'left' | 'right' | 'middle' | 'x1' | 'x2', down: boolean): void;
  sendMouseWheel(vSteps: number, hSteps: number): void;
  sendKey(vkCode: number, down: boolean, scanCode?: number, isExtended?: boolean): void;
  releaseAllInputs(): void;
  disconnect(): Promise<void>;
}

export interface EdgeHookLike {
  isRunning(): boolean;
  start(initialConfig?: {
    enabled: boolean;
    side: SeamlessCursorSide;
    triggerMode: SeamlessCursorTriggerMode;
    dwellMs: number;
  }): Promise<void>;
  configure(config: {
    enabled: boolean;
    side: SeamlessCursorSide;
    triggerMode: SeamlessCursorTriggerMode;
    dwellMs: number;
  }): void;
  capture(): void;
  release(x: number, y: number): void;
  stop(): Promise<void>;
}

export interface SeamlessUhidCursorServiceOptions {
  getSettings: () => AppSettings;
  preloadPath?: string;
  devServerUrl?: string;
  distHtmlPath?: string;
  dwellMs?: number;
  onStatusChanged?: (status: SeamlessCursorStatus, reason?: string) => void;
  shieldAdapter?: CursorShieldAdapter | null;
  sessionFactory?: (
    opts: ScrcpyUhidSessionOptions,
    handlers: { onDisconnected: (reason: string) => void }
  ) => UhidSessionLike;
  hookFactory?: (handlers: {
    onEvent: (event: Win32HookEvent) => void;
    onExit: (reason: string) => void;
  }) => EdgeHookLike;
}

/**
 * Headless scrcpy-server UHID + Windows WH_MOUSE_LL/WH_KEYBOARD_LL を統合し、
 * 左 Alt 不要で画面端を往復できる真のシームレスカーソルサービス。
 */
export class SeamlessUhidCursorService {
  private readonly getSettings: () => AppSettings;
  private readonly dwellMs: number;
  private readonly onStatusChanged?: (status: SeamlessCursorStatus, reason?: string) => void;
  private readonly shield: CursorShieldAdapter | null;
  private readonly sessionFactory: NonNullable<SeamlessUhidCursorServiceOptions['sessionFactory']>;
  private readonly hookFactory: NonNullable<SeamlessUhidCursorServiceOptions['hookFactory']>;

  private session: UhidSessionLike | null = null;
  private hook: EdgeHookLike | null = null;
  private readonly tracker = new PhoneCursorTracker();

  private standby = false;
  private active = false;
  private currentSerial: string | null = null;
  private lastError: string | null = null;

  private lastEdgeBounds = {
    vLeft: 0,
    vTop: 0,
    vWidth: 1920,
    vHeight: 1080
  };
  private vWheelAcc = 0;
  private hWheelAcc = 0;

  constructor(options: SeamlessUhidCursorServiceOptions) {
    this.getSettings = options.getSettings;
    this.dwellMs = options.dwellMs ?? DEFAULT_EDGE_DWELL_MS;
    this.onStatusChanged = options.onStatusChanged;

    if (options.shieldAdapter !== undefined) {
      this.shield = options.shieldAdapter;
    } else if (options.preloadPath && options.distHtmlPath && resolveElectronModule()) {
      this.shield = new ElectronCursorShieldAdapter({
        preloadPath: options.preloadPath,
        devServerUrl: options.devServerUrl,
        distHtmlPath: options.distHtmlPath
      });
    } else {
      this.shield = null;
    }

    this.sessionFactory =
      options.sessionFactory ??
      ((opts, handlers) =>
        new ScrcpyUhidSession({
          ...opts,
          onDisconnected: handlers.onDisconnected
        }));

    this.hookFactory =
      options.hookFactory ??
      ((handlers) =>
        new Win32EdgeHookManager({
          onEvent: handlers.onEvent,
          onExit: handlers.onExit
        }));
  }

  getStatus(): SeamlessCursorStatus {
    const settings = this.getSettings();
    return {
      enabled: settings.seamlessCursorEnabled,
      standby: this.standby,
      active: this.active,
      triggerMode: settings.seamlessCursorTriggerMode,
      side: settings.seamlessCursorSide,
      hotkey: settings.seamlessCursorHotkey,
      backend: 'scrcpy_uhid',
      serial: this.currentSerial,
      lastError: this.lastError
    };
  }

  async startStandby(params: {
    serial: string;
    adbCommand: string;
    scrcpyServerPath: string;
  }): Promise<SeamlessCursorStatus> {
    if (this.standby && this.currentSerial === params.serial && this.session?.isConnected()) {
      this.syncHookConfig();
      return this.getStatus();
    }

    await this.stopStandby('restart');

    this.lastError = null;
    const session = this.sessionFactory(
      {
        adbCommand: params.adbCommand,
        scrcpyServerPath: params.scrcpyServerPath,
        serial: params.serial
      },
      {
        onDisconnected: (reason) => {
          this.handleBackendDropped(reason);
        }
      }
    );

    const hook = this.hookFactory({
      onEvent: (event) => {
        this.handleHookEvent(event);
      },
      onExit: (reason) => {
        this.handleBackendDropped(reason);
      }
    });

    try {
      const displaySize = await session.connect();
      this.tracker.setDisplaySize(displaySize.width, displaySize.height);

      const settings = this.getSettings();
      await hook.start({
        enabled: settings.seamlessCursorEnabled,
        side: settings.seamlessCursorSide,
        triggerMode: settings.seamlessCursorTriggerMode,
        dwellMs: this.dwellMs
      });

      this.session = session;
      this.hook = hook;
      this.currentSerial = params.serial;
      this.standby = true;
      this.active = false;
      this.vWheelAcc = 0;
      this.hWheelAcc = 0;
      this.onStatusChanged?.(this.getStatus(), 'standby_started');
      return this.getStatus();
    } catch (err) {
      this.lastError = err instanceof Error ? err.message : String(err);
      try {
        await hook.stop();
      } catch {
        // ignore
      }
      try {
        await session.disconnect();
      } catch {
        // ignore
      }
      this.session = null;
      this.hook = null;
      this.currentSerial = null;
      this.standby = false;
      this.active = false;
      this.onStatusChanged?.(this.getStatus(), 'start_failed');
      throw err;
    }
  }

  async stopStandby(reason = 'stopped'): Promise<SeamlessCursorStatus> {
    const hadState = this.standby || this.active || this.session !== null || this.hook !== null;
    this.active = false;
    this.standby = false;
    this.currentSerial = null;
    this.vWheelAcc = 0;
    this.hWheelAcc = 0;
    this.shield?.hide();

    const hook = this.hook;
    this.hook = null;
    if (hook) {
      try {
        await hook.stop();
      } catch {
        // ignore
      }
    }

    const session = this.session;
    this.session = null;
    if (session) {
      try {
        await session.disconnect();
      } catch {
        // ignore
      }
    }

    if (hadState) {
      this.onStatusChanged?.(this.getStatus(), reason);
    }
    return this.getStatus();
  }

  enterNow(): boolean {
    if (!this.standby || !this.hook || !this.session?.isConnected()) {
      return false;
    }
    if (this.active) return true;
    this.hook.capture();
    return true;
  }

  exitToPc(reason = 'manual'): boolean {
    if (!this.active) return false;
    this.releaseToPcAtRatio(0.5, reason, true);
    return true;
  }

  syncHookConfig(): void {
    const settings = this.getSettings();
    if (!settings.seamlessCursorEnabled && (this.standby || this.active)) {
      void this.stopStandby('disabled');
      return;
    }
    this.hook?.configure({
      enabled: settings.seamlessCursorEnabled,
      side: settings.seamlessCursorSide,
      triggerMode: settings.seamlessCursorTriggerMode,
      dwellMs: this.dwellMs
    });
  }

  destroy(): void {
    void this.stopStandby('destroy');
    this.shield?.destroy?.();
  }

  private handleBackendDropped(reason: string): void {
    if (!this.standby && !this.active && !this.session && !this.hook) {
      return;
    }
    this.lastError = reason;
    void this.stopStandby('backend_disconnected');
  }

  private releaseToPcAtRatio(yRatio: number, reason: string, tellHook: boolean): void {
    const settings = this.getSettings();
    this.active = false;
    this.vWheelAcc = 0;
    this.hWheelAcc = 0;
    this.session?.releaseAllInputs();
    this.shield?.hide();

    if (tellHook && this.hook) {
      const { vLeft, vTop, vWidth, vHeight } = this.lastEdgeBounds;
      const returnX =
        settings.seamlessCursorSide === 'right' ? vLeft + vWidth - 14 : vLeft + 14;
      const clampedRatio = Number.isFinite(yRatio) ? Math.max(0.03, Math.min(0.97, yRatio)) : 0.5;
      const returnY = Math.round(vTop + clampedRatio * Math.max(1, vHeight - 1));
      this.hook.release(returnX, returnY);
    }

    this.onStatusChanged?.(this.getStatus(), reason);
  }

  private handleHookEvent(ev: Win32HookEvent): void {
    const settings = this.getSettings();
    switch (ev.event) {
      case 'edge_enter':
      case 'captured': {
        if (!this.standby || !this.session?.isConnected()) return;
        this.lastEdgeBounds = {
          vLeft: ev.vLeft,
          vTop: ev.vTop,
          vWidth: ev.vWidth,
          vHeight: ev.vHeight
        };
        this.active = true;
        this.vWheelAcc = 0;
        this.hWheelAcc = 0;

        this.shield?.showAtPhysicalPoint(ev.anchorX, ev.anchorY, settings.seamlessCursorSide);
        const calibrationMoves = this.tracker.enterFromPcEdge(
          settings.seamlessCursorSide,
          ev.yRatio
        );
        for (const step of calibrationMoves) {
          this.session.sendMouseDelta(step.dx, step.dy);
        }
        this.onStatusChanged?.(this.getStatus(), ev.event);
        break;
      }

      case 'move': {
        if (!this.active || !this.session?.isConnected()) return;
        const moveRes = this.tracker.applyMove(ev.dx, ev.dy);
        if (moveRes.returnedToPc) {
          this.releaseToPcAtRatio(moveRes.returnYRatio, 'edge_return', true);
          return;
        }
        if (moveRes.sendDx !== 0 || moveRes.sendDy !== 0) {
          this.session.sendMouseDelta(moveRes.sendDx, moveRes.sendDy);
        }
        break;
      }

      case 'mouse_button': {
        if (!this.active || !this.session?.isConnected()) return;
        this.session.setMouseButton(ev.button, ev.down);
        break;
      }

      case 'mouse_wheel': {
        if (!this.active || !this.session?.isConnected()) return;
        this.vWheelAcc += ev.v;
        this.hWheelAcc += ev.h;
        const vSteps = Math.trunc(this.vWheelAcc / 120);
        const hSteps = Math.trunc(this.hWheelAcc / 120);
        this.vWheelAcc -= vSteps * 120;
        this.hWheelAcc -= hSteps * 120;
        if (vSteps !== 0 || hSteps !== 0) {
          this.session.sendMouseWheel(vSteps, hSteps);
        }
        break;
      }

      case 'key': {
        if (!this.active || !this.session?.isConnected()) return;
        this.session.sendKey(ev.vk, ev.down, ev.scan, ev.ext);
        break;
      }

      case 'escape':
      case 'hotkey_release': {
        if (this.active) {
          // フック側がすでに captured=false + SetCursorPos 済み
          this.releaseToPcAtRatio(0.5, ev.event, false);
        }
        break;
      }

      case 'error': {
        this.handleBackendDropped(ev.message);
        break;
      }

      default:
        break;
    }
  }
}

/**
 * 純粋状態遷移テスト向けのシームレスカーソルコントローラ。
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
    this.triggerMode = options.triggerMode ?? 'edge_instant';
    this.side = options.side ?? 'right';
    this.hotkey = options.hotkey ?? 'CommandOrControl+Alt+Right';
    this.backend = options.backend ?? 'scrcpy_uhid';
    this.dwellMs = options.dwellMs ?? DEFAULT_EDGE_DWELL_MS;
    this.onStateChange = options.onStateChange;
    this.onEvent = options.onEvent;
    this.onExternalTrigger = options.onExternalTrigger;
    this.overlayAdapter = options.overlayAdapter ?? null;
  }

  isActive(): boolean {
    return this.active;
  }

  getStatus(): SeamlessCursorStatus {
    return {
      enabled: this.enabled,
      standby: false,
      active: this.active,
      triggerMode: this.triggerMode,
      side: this.side,
      hotkey: this.hotkey,
      backend: this.backend,
      serial: null,
      lastError: null
    };
  }

  enter(): boolean {
    if (!this.enabled || this.active) {
      return false;
    }
    this.edgeDwellStartedAt = null;
    if (this.onExternalTrigger) {
      this.onExternalTrigger();
      return true;
    }
    this.active = true;
    this.overlayAdapter?.show(this.side);
    this.onStateChange?.(this.getStatus(), 'enter');
    return true;
  }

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

  toggle(): boolean {
    if (this.active) {
      this.exit('toggle');
      return false;
    }
    return this.enter();
  }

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
    }

    if (!this.enabled && this.active) {
      this.exit('disabled');
    }

    return this.getStatus();
  }

  emitEvent(command: SeamlessCursorEventCommand): boolean {
    if (!this.active || !isValidSeamlessCursorEvent(command)) {
      return false;
    }
    this.onEvent?.(command);
    return true;
  }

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

export type SeamlessHotkeyAction =
  | 'exit_to_pc'
  | 'start_standby'
  | 'stop_standby'
  | 'enter_now'
  | 'start_and_enter';

/**
 * 現在の待機／アクティブ状態とトリガー設定から、シームレスカーソル用ホットキー押下時の動作を決定する。
 */
export function resolveSeamlessHotkeyAction(
  status: Pick<SeamlessCursorStatus, 'standby' | 'active'>,
  triggerMode: SeamlessCursorTriggerMode
): SeamlessHotkeyAction {
  if (status.active) {
    return 'exit_to_pc';
  }
  if (triggerMode === 'hotkey_only') {
    return status.standby ? 'enter_now' : 'start_and_enter';
  }
  return status.standby ? 'stop_standby' : 'start_standby';
}
