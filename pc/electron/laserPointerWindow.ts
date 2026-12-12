import { BrowserWindow, screen } from 'electron';
import type { LaserDisplayTarget, RemoteInputCommand } from './protocol';
import type { LaserState } from './types';

// Electron 43 の Windows では 'floating' だと最前面にならず、ほかの窓の後ろに隠れた（edgeDropWindow.ts と同じ）
const LASER_TOP_LEVEL = 'screen-saver' as const;
// renderer への送信は 16ms に 1 回まで
const SEND_INTERVAL_MS = 16;
// 消してから窓を hide するまでの時間
const HIDE_DELAY_MS = 3000;
export const LASER_STATE_CHANNEL = 'linkflow:laser-state';

export interface LaserDisplayInfo {
  id: number;
  bounds: { x: number; y: number; width: number; height: number };
}

/**
 * レーザーを出す画面を選ぶ。external は外部ディスプレイ（プライマリ以外で面積が最大のもの）、なければプライマリ。
 */
export function pickLaserDisplay(
  displays: LaserDisplayInfo[],
  primaryId: number,
  target: LaserDisplayTarget
): LaserDisplayInfo | null {
  const primary = displays.find((d) => d.id === primaryId) ?? displays[0] ?? null;
  if (target === 'primary') return primary;
  let best: LaserDisplayInfo | null = null;
  for (const d of displays) {
    if (d.id === primaryId) continue;
    if (!best || d.bounds.width * d.bounds.height > best.bounds.width * best.bounds.height) {
      best = d;
    }
  }
  return best ?? primary;
}

function clamp01(value: number): number {
  if (!Number.isFinite(value)) return 0;
  return Math.max(0, Math.min(1, value));
}

/** 点の位置を割合の移動量で動かし、0〜1 に収める */
export function applyLaserMove(
  pos: { x: number; y: number },
  dx: number,
  dy: number
): { x: number; y: number } {
  return { x: clamp01(pos.x + dx), y: clamp01(pos.y + dy) };
}

export interface LaserPointerOptions {
  preloadPath: string;
  devServerUrl?: string;
  distHtmlPath: string;
}

/**
 * 発表モードのレーザーポインター用の透明な重ね窓を管理する。
 * 窓は初回の start で作って使い回し、stop の約 3 秒後に hide する。マウスイベントは下のアプリへ抜ける。
 */
export class LaserPointerWindowManager {
  private win: BrowserWindow | null = null;
  private displayId: number | null = null;
  private pos = { x: 0.5, y: 0.5 };
  private visible = false;
  private ready = false;
  private sendTimer: NodeJS.Timeout | null = null;
  private hideTimer: NodeJS.Timeout | null = null;
  private lastSentAt = 0;

  constructor(private readonly options: LaserPointerOptions) {}

  handle(cmd: RemoteInputCommand): void {
    switch (cmd.action) {
      case 'laser_start':
        this.start(cmd.display);
        break;
      case 'laser_move':
        if (!this.visible) return;
        this.pos = applyLaserMove(this.pos, cmd.dx, cmd.dy);
        this.scheduleSend();
        break;
      case 'laser_stop':
        this.stop();
        break;
      default:
        break;
    }
  }

  destroy(): void {
    this.clearTimers();
    this.visible = false;
    const win = this.win;
    this.win = null;
    this.ready = false;
    if (win && !win.isDestroyed()) win.destroy();
  }

  private start(target: LaserDisplayTarget): void {
    const displays = screen.getAllDisplays();
    const picked = pickLaserDisplay(displays, screen.getPrimaryDisplay().id, target);
    if (!picked) return;

    if (this.hideTimer) {
      clearTimeout(this.hideTimer);
      this.hideTimer = null;
    }

    const win = this.ensureWindow(picked);
    // 画面が変わった場合はその画面へ移す
    if (this.displayId !== picked.id || this.displayId === null) {
      this.displayId = picked.id;
      win.setBounds(picked.bounds);
    }
    this.pos = { x: 0.5, y: 0.5 };
    this.visible = true;
    if (!win.isVisible()) {
      win.showInactive();
      // 表示前に指定した最前面は Windows で効かないことがあるため、表示後にもう一度指定する
      win.setAlwaysOnTop(true, LASER_TOP_LEVEL);
      // 表示前は作業領域（タスクバーを除く）に縮められることがあるため、表示後に画面全体へ合わせ直す
      win.setBounds(picked.bounds);
    }
    this.flush();
  }

  private stop(): void {
    if (!this.win || this.win.isDestroyed()) return;
    this.visible = false;
    this.flush();
    if (this.hideTimer) clearTimeout(this.hideTimer);
    this.hideTimer = setTimeout(() => {
      this.hideTimer = null;
      if (!this.visible && this.win && !this.win.isDestroyed()) {
        this.win.hide();
      }
    }, HIDE_DELAY_MS);
  }

  private ensureWindow(display: LaserDisplayInfo): BrowserWindow {
    if (this.win && !this.win.isDestroyed()) return this.win;

    const win = new BrowserWindow({
      ...display.bounds,
      transparent: true,
      frame: false,
      resizable: false,
      movable: false,
      minimizable: false,
      maximizable: false,
      skipTaskbar: true,
      focusable: false,
      hasShadow: false,
      show: false,
      alwaysOnTop: true,
      webPreferences: {
        preload: this.options.preloadPath,
        contextIsolation: true,
        nodeIntegration: false
      }
    });
    win.setAlwaysOnTop(true, LASER_TOP_LEVEL);
    win.setIgnoreMouseEvents(true);
    this.displayId = display.id;
    this.ready = false;

    if (this.options.devServerUrl) {
      const targetUrl = new URL(this.options.devServerUrl);
      targetUrl.searchParams.set('mode', 'laser');
      void win.loadURL(targetUrl.toString());
    } else {
      void win.loadFile(this.options.distHtmlPath, { query: { mode: 'laser' } });
    }
    win.webContents.once('did-finish-load', () => {
      this.ready = true;
      this.flush();
    });
    win.on('closed', () => {
      if (this.win === win) {
        this.win = null;
        this.ready = false;
        this.visible = false;
        this.clearTimers();
      }
    });
    this.win = win;
    return win;
  }

  /** 16ms に 1 回までにまとめて、最後の位置だけ送る */
  private scheduleSend(): void {
    if (this.sendTimer) return;
    const wait = Math.max(0, SEND_INTERVAL_MS - (Date.now() - this.lastSentAt));
    this.sendTimer = setTimeout(() => {
      this.sendTimer = null;
      this.flush();
    }, wait);
  }

  private flush(): void {
    if (!this.win || this.win.isDestroyed() || !this.ready) return;
    this.lastSentAt = Date.now();
    const state: LaserState = { visible: this.visible, x: this.pos.x, y: this.pos.y };
    this.win.webContents.send(LASER_STATE_CHANNEL, state);
  }

  private clearTimers(): void {
    if (this.sendTimer) clearTimeout(this.sendTimer);
    if (this.hideTimer) clearTimeout(this.hideTimer);
    this.sendTimer = null;
    this.hideTimer = null;
  }
}
