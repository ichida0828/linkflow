import { BrowserWindow, screen } from 'electron';

export type EdgeDropSide = 'right' | 'left';

const COLLAPSED_WIDTH = 10;
const DEFAULT_COLLAPSED_HEIGHT = 180;
const MIN_BAR_HEIGHT = 80;
const MAX_BAR_HEIGHT = 400;
const EXPANDED_WIDTH = 260;
const EXPANDED_HEIGHT = 320;
// Electron 43 の Windows では 'floating' だと最前面にならず、メイン画面などの後ろに隠れた（2026-12-11 確認）。
// Windows では 'screen-saver' も同じ「常に手前」の扱い
const EDGE_TOP_LEVEL = 'screen-saver' as const;

function clamp(value: number, min: number, max: number): number {
  if (!Number.isFinite(value)) return min;
  return Math.max(min, Math.min(max, Math.round(value)));
}

/**
 * 実際のウィンドウ幅に合わせた x 座標。右側に置くときはウィンドウの右端を指定どおりの位置（画面端）にそろえる。
 */
export function alignToEdge(
  side: EdgeDropSide,
  requested: { x: number; width: number },
  actualWidth: number
): number {
  if (side !== 'right') return requested.x;
  return requested.x + requested.width - actualWidth;
}

export interface EdgeDropControllerOptions {
  preloadPath: string;
  devServerUrl?: string;
  distHtmlPath: string;
  side: EdgeDropSide;
  enabled: boolean;
  verticalPos?: number;
  barHeight?: number;
}

/**
 * 画面端エッジドロップゾーンウィンドウの生成・展開/格納・左右/上下位置・長さ切り替えを管理するクラス。
 */
export class EdgeDropWindowManager {
  private win: BrowserWindow | null = null;
  private side: EdgeDropSide;
  private enabled: boolean;
  private verticalPos: number;
  private barHeight: number;
  private expanded = false;
  private readonly preloadPath: string;
  private readonly devServerUrl?: string;
  private readonly distHtmlPath: string;

  constructor(options: EdgeDropControllerOptions) {
    this.preloadPath = options.preloadPath;
    this.devServerUrl = options.devServerUrl;
    this.distHtmlPath = options.distHtmlPath;
    this.side = options.side;
    this.enabled = options.enabled;
    this.verticalPos = clamp(options.verticalPos ?? 100, 0, 100);
    this.barHeight = clamp(options.barHeight ?? DEFAULT_COLLAPSED_HEIGHT, MIN_BAR_HEIGHT, MAX_BAR_HEIGHT);
  }

  getWindow(): BrowserWindow | null {
    return this.win;
  }

  syncSettings(enabled: boolean, side: EdgeDropSide, verticalPos?: number, barHeight?: number): void {
    this.enabled = enabled;
    this.side = side;
    if (verticalPos !== undefined) {
      this.verticalPos = clamp(verticalPos, 0, 100);
    }
    if (barHeight !== undefined) {
      this.barHeight = clamp(barHeight, MIN_BAR_HEIGHT, MAX_BAR_HEIGHT);
    }

    if (!enabled) {
      this.destroy();
      return;
    }

    if (!this.win || this.win.isDestroyed()) {
      this.create();
    } else {
      this.applyBounds(this.expanded);
    }
  }

  setExpanded(expanded: boolean): void {
    this.expanded = expanded;
    if (!this.win || this.win.isDestroyed()) return;
    this.applyBounds(expanded);
  }

  create(): BrowserWindow | null {
    if (!this.enabled) return null;
    if (this.win && !this.win.isDestroyed()) return this.win;

    const bounds = this.computeBounds(false);
    const win = new BrowserWindow({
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

    win.setAlwaysOnTop(true, EDGE_TOP_LEVEL);
    if (process.platform !== 'win32') {
      try {
        win.setVisibleOnAllWorkspaces(true, { visibleOnFullScreen: true });
      } catch {
        // 未対応環境は無視
      }
    }

    if (this.devServerUrl) {
      const targetUrl = new URL(this.devServerUrl);
      targetUrl.searchParams.set('mode', 'edge-drop');
      void win.loadURL(targetUrl.toString());
    } else {
      void win.loadFile(this.distHtmlPath, { query: { mode: 'edge-drop' } });
    }

    win.once('ready-to-show', () => {
      if (!win.isDestroyed() && this.enabled) {
        this.applyBounds(this.expanded);
        win.showInactive();
        // 表示前に指定した最前面は Windows で効かないことがあるため、表示後にもう一度指定する
        win.setAlwaysOnTop(true, EDGE_TOP_LEVEL);
      }
    });

    win.on('closed', () => {
      this.win = null;
      this.expanded = false;
    });

    this.win = win;
    return win;
  }

  destroy(): void {
    if (this.win && !this.win.isDestroyed()) {
      this.win.close();
    }
    this.win = null;
    this.expanded = false;
  }

  private computeBounds(expanded: boolean): { x: number; y: number; width: number; height: number } {
    const workArea = screen.getPrimaryDisplay().workArea;
    const collapsedHeight = clamp(this.barHeight, MIN_BAR_HEIGHT, MAX_BAR_HEIGHT);
    const width = expanded ? EXPANDED_WIDTH : COLLAPSED_WIDTH;
    const height = expanded ? Math.max(EXPANDED_HEIGHT, collapsedHeight) : collapsedHeight;
    const x = this.side === 'right' ? workArea.x + workArea.width - width : workArea.x;
    const ratio = clamp(this.verticalPos, 0, 100) / 100;
    const y = Math.round(workArea.y + Math.max(0, workArea.height - height) * ratio);
    return { x, y, width, height };
  }

  private applyBounds(expanded: boolean): void {
    if (!this.win || this.win.isDestroyed()) return;
    const bounds = this.computeBounds(expanded);
    this.win.setBounds(bounds, false);
    // OS が指定より広くした場合（最小幅など）、右端に置くときは実際の幅で画面端にそろえ直す。
    // 帯はウィンドウの右端に描くため、ずれると画面の外に出て見えなくなる
    const actual = this.win.getBounds();
    const fixedX = alignToEdge(this.side, bounds, actual.width);
    if (fixedX !== actual.x) {
      this.win.setBounds({ ...actual, x: fixedX }, false);
    }
  }
}
