import { BrowserWindow, screen } from 'electron';

export type EdgeDropSide = 'right' | 'left';

const COLLAPSED_WIDTH = 10;
const COLLAPSED_HEIGHT = 180;
const EXPANDED_WIDTH = 260;
const EXPANDED_HEIGHT = 320;

export interface EdgeDropControllerOptions {
  preloadPath: string;
  devServerUrl?: string;
  distHtmlPath: string;
  side: EdgeDropSide;
  enabled: boolean;
}

/**
 * 画面端エッジドロップゾーンウィンドウの生成・展開/格納・左右切り替えを管理するクラス。
 */
export class EdgeDropWindowManager {
  private win: BrowserWindow | null = null;
  private side: EdgeDropSide;
  private enabled: boolean;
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
  }

  getWindow(): BrowserWindow | null {
    return this.win;
  }

  syncSettings(enabled: boolean, side: EdgeDropSide): void {
    this.enabled = enabled;
    this.side = side;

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

    win.setAlwaysOnTop(true, 'floating');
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
        win.showInactive();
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
    const width = expanded ? EXPANDED_WIDTH : COLLAPSED_WIDTH;
    const height = expanded ? EXPANDED_HEIGHT : COLLAPSED_HEIGHT;
    const x = this.side === 'right' ? workArea.x + workArea.width - width : workArea.x;
    const y = Math.round(workArea.y + (workArea.height - height) / 2);
    return { x, y, width, height };
  }

  private applyBounds(expanded: boolean): void {
    if (!this.win || this.win.isDestroyed()) return;
    const bounds = this.computeBounds(expanded);
    this.win.setBounds(bounds, false);
  }
}
