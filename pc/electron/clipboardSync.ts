import crypto from 'node:crypto';
import {
  CLIPBOARD_IMAGE_MAX_BYTES,
  CLIPBOARD_LOOP_COOLDOWN_MS,
  CLIPBOARD_TEXT_MAX_BYTES,
  hashClipboardBuffer,
  hashClipboardText,
  type ClipboardOrigin
} from './protocol';
import type { AppSettings, ClipboardHistoryItem } from './types';

export interface ClipboardAdapter {
  readText(): string;
  writeText(text: string): void;
  readImagePng(): Buffer | null;
  writeImagePng(pngBuffer: Buffer): void;
  /**
   * 画像が載っているかの軽量判定（任意）。
   * false のときだけ画像なしと見なし、PNG 変換とハッシュ計算を省く。
   */
  hasImage?(): boolean;
}

/**
 * clipboard.availableFormats() の結果から画像の有無を判定する。
 * 形式一覧が空（判定不能）の場合は安全側で true を返し、従来どおり readImagePng に委ねる。
 */
export function formatsIndicateImage(formats: readonly string[]): boolean {
  if (formats.length === 0) return true;
  return formats.some((f) => f.startsWith('image/'));
}

interface ElectronClipboardModules {
  clipboard: {
    readText(): string;
    writeText(text: string): void;
    readImage(): { isEmpty(): boolean; toPNG(): Buffer };
    writeImage(img: unknown): void;
    availableFormats(): string[];
  };
  nativeImage: {
    createFromBuffer(buf: Buffer): {
      isEmpty(): boolean;
      resize(opts: { width: number }): { toDataURL(): string };
      toDataURL(): string;
    };
  };
}

function resolveElectronClipboard(): ElectronClipboardModules | null {
  try {
    if (!process.versions?.electron) return null;
    // eslint-disable-next-line @typescript-eslint/no-var-requires
    return require('electron') as ElectronClipboardModules;
  } catch {
    return null;
  }
}

/**
 * Electron clipboard / nativeImage を使った既定のクリップボードアダプター。
 */
export class ElectronClipboardAdapter implements ClipboardAdapter {
  readText(): string {
    const mod = resolveElectronClipboard();
    if (!mod) return '';
    return mod.clipboard.readText();
  }

  writeText(text: string): void {
    const mod = resolveElectronClipboard();
    if (!mod) return;
    mod.clipboard.writeText(text);
  }

  hasImage(): boolean {
    const mod = resolveElectronClipboard();
    if (!mod) return true;
    try {
      return formatsIndicateImage(mod.clipboard.availableFormats());
    } catch {
      // 判定に失敗したら従来どおり読み取りに進む
      return true;
    }
  }

  readImagePng(): Buffer | null {
    const mod = resolveElectronClipboard();
    if (!mod) return null;
    const img = mod.clipboard.readImage();
    if (img.isEmpty()) return null;
    const png = img.toPNG();
    return png.length > 0 ? png : null;
  }

  writeImagePng(pngBuffer: Buffer): void {
    const mod = resolveElectronClipboard();
    if (!mod) return;
    const img = mod.nativeImage.createFromBuffer(pngBuffer);
    if (!img.isEmpty()) {
      mod.clipboard.writeImage(img);
    }
  }
}

function defaultMakeImagePreviewDataUrl(pngBuffer: Buffer): string | undefined {
  const mod = resolveElectronClipboard();
  if (mod) {
    try {
      const img = mod.nativeImage.createFromBuffer(pngBuffer);
      if (!img.isEmpty()) {
        return img.resize({ width: 160 }).toDataURL();
      }
    } catch {
      // フォールバックへ
    }
  }
  if (pngBuffer.length <= 512 * 1024) {
    return `data:image/png;base64,${pngBuffer.toString('base64')}`;
  }
  return undefined;
}

export interface ClipboardSyncCallbacks {
  getSettings: () => AppSettings;
  isMetered: () => boolean;
  sendTextToAndroid: (text: string, hash: string) => Promise<boolean>;
  sendImageToAndroid: (pngBuffer: Buffer, hash: string) => Promise<boolean>;
  onHistoryUpdated?: (history: ClipboardHistoryItem[]) => void;
}

export interface ClipboardSyncOptions {
  adapter?: ClipboardAdapter;
  pollIntervalMs?: number;
  cooldownMs?: number;
  now?: () => number;
  makeImagePreviewDataUrl?: (pngBuffer: Buffer) => string | undefined;
}

const MAX_CLIPBOARD_HISTORY = 20;

/**
 * 500ms 間隔の双方向クリップボード監視・ループ防止・履歴管理を行うクラス。
 */
export class ClipboardSyncManager {
  private readonly adapter: ClipboardAdapter;
  private readonly callbacks: ClipboardSyncCallbacks;
  private readonly pollIntervalMs: number;
  private readonly cooldownMs: number;
  private readonly now: () => number;
  private readonly makeImagePreviewDataUrl: (pngBuffer: Buffer) => string | undefined;

  private pollTimer: NodeJS.Timeout | null = null;
  private pollingInFlight = false;
  private lastTextHash: string | null = null;
  private lastImageHash: string | null = null;
  private lastAppliedHash: string | null = null;
  private lastAppliedAt = 0;
  private history: ClipboardHistoryItem[] = [];

  constructor(callbacks: ClipboardSyncCallbacks, options: ClipboardSyncOptions = {}) {
    this.callbacks = callbacks;
    this.adapter = options.adapter ?? new ElectronClipboardAdapter();
    this.pollIntervalMs = options.pollIntervalMs ?? 500;
    this.cooldownMs = options.cooldownMs ?? CLIPBOARD_LOOP_COOLDOWN_MS;
    this.now = options.now ?? (() => Date.now());
    this.makeImagePreviewDataUrl = options.makeImagePreviewDataUrl ?? defaultMakeImagePreviewDataUrl;
  }

  getHistory(): ClipboardHistoryItem[] {
    return [...this.history];
  }

  /**
   * 現在のクリップボードを初期ベースラインとして取り込み、500ms ポーリングを開始する。
   */
  start(): void {
    if (this.pollTimer) return;
    this.captureBaseline();
    this.pollTimer = setInterval(() => {
      void this.pollOnce();
    }, this.pollIntervalMs);
  }

  stop(): void {
    if (this.pollTimer) {
      clearInterval(this.pollTimer);
      this.pollTimer = null;
    }
  }

  /**
   * 現在のクリップボード状態を未送信のままベースラインとして記録する。
   */
  captureBaseline(): void {
    const text = this.adapter.readText();
    this.lastTextHash =
      text && Buffer.byteLength(text, 'utf8') <= CLIPBOARD_TEXT_MAX_BYTES ? hashClipboardText(text) : null;

    const png = this.adapter.readImagePng();
    this.lastImageHash =
      png && png.length > 0 && png.length <= CLIPBOARD_IMAGE_MAX_BYTES ? hashClipboardBuffer(png) : null;
  }

  private isSuppressedByCooldown(hash: string): boolean {
    if (!this.lastAppliedHash) return false;
    if (this.lastAppliedHash !== hash) return false;
    return this.now() - this.lastAppliedAt < this.cooldownMs;
  }

  private recordHistory(item: ClipboardHistoryItem): void {
    this.history = [item, ...this.history].slice(0, MAX_CLIPBOARD_HISTORY);
    this.callbacks.onHistoryUpdated?.(this.getHistory());
  }

  /**
   * 1回分のクリップボード変化検知を実行する（単体テストからも直接呼び出し可能）。
   */
  async pollOnce(): Promise<void> {
    if (this.pollingInFlight) return;
    this.pollingInFlight = true;
    try {
      const settings = this.callbacks.getSettings();

      const text = this.adapter.readText();
      if (text && text.length > 0) {
        const byteLength = Buffer.byteLength(text, 'utf8');
        if (byteLength <= CLIPBOARD_TEXT_MAX_BYTES) {
          const hash = hashClipboardText(text);
          if (hash !== this.lastTextHash) {
            this.lastTextHash = hash;
            if (settings.clipboardSyncEnabled && !this.isSuppressedByCooldown(hash)) {
              this.recordHistory({
                id: crypto.randomUUID(),
                kind: 'text',
                origin: 'pc',
                hash,
                text,
                byteLength,
                ts: this.now()
              });
              await this.callbacks.sendTextToAndroid(text, hash);
            }
          }
        }
      } else {
        this.lastTextHash = null;
      }

      // 画像形式が無いと分かれば高コストな PNG 変換を省く
      let hasImage = true;
      if (this.adapter.hasImage) {
        try {
          hasImage = this.adapter.hasImage();
        } catch {
          hasImage = true;
        }
      }
      const png = hasImage ? this.adapter.readImagePng() : null;
      if (png && png.length > 0) {
        if (png.length <= CLIPBOARD_IMAGE_MAX_BYTES) {
          const hash = hashClipboardBuffer(png);
          if (hash !== this.lastImageHash) {
            this.lastImageHash = hash;
            const blockedByMetered =
              this.callbacks.isMetered() && settings.meteredSyncMode === 'manual_only';
            if (settings.clipboardSyncEnabled && !blockedByMetered && !this.isSuppressedByCooldown(hash)) {
              this.recordHistory({
                id: crypto.randomUUID(),
                kind: 'image',
                origin: 'pc',
                hash,
                imageDataUrl: this.makeImagePreviewDataUrl(png),
                byteLength: png.length,
                ts: this.now()
              });
              await this.callbacks.sendImageToAndroid(png, hash);
            }
          }
        }
      } else {
        this.lastImageHash = null;
      }
    } finally {
      this.pollingInFlight = false;
    }
  }

  /**
   * Android から受信したテキストを PC クリップボードへ適用し、ループ防止クールダウンを設定する。
   */
  applyRemoteText(text: string, hash: string | undefined, origin: ClipboardOrigin): { applied: boolean; hash: string } {
    const computedHash = hashClipboardText(text);
    const effectiveHash = hash && /^[0-9a-f]{64}$/i.test(hash) ? hash.toLowerCase() : computedHash;

    if (origin === 'pc') {
      return { applied: false, hash: effectiveHash };
    }
    if (!this.callbacks.getSettings().clipboardSyncEnabled) {
      return { applied: false, hash: effectiveHash };
    }
    const byteLength = Buffer.byteLength(text, 'utf8');
    if (byteLength > CLIPBOARD_TEXT_MAX_BYTES) {
      return { applied: false, hash: effectiveHash };
    }
    // すでに PC のクリップボードにある文字なら書き直さない
    // （ADB 経由で先に届いた分を、スマホのアプリが後から送ってきたときに履歴が二重にならないように）
    if (computedHash === this.lastTextHash && this.adapter.readText() === text) {
      return { applied: false, hash: computedHash };
    }

    this.lastAppliedHash = computedHash;
    this.lastAppliedAt = this.now();
    this.lastTextHash = computedHash;
    this.adapter.writeText(text);

    this.recordHistory({
      id: crypto.randomUUID(),
      kind: 'text',
      origin,
      hash: computedHash,
      text,
      byteLength,
      ts: this.now()
    });

    return { applied: true, hash: computedHash };
  }

  /**
   * ADB（scrcpy-server）経由で検知したスマホのコピーを PC クリップボードへ反映する。
   * PC から送った文字がスマホに入ったことによる変化（こだま）や、すでに PC にある文字は無視する。
   */
  applyPhoneClipboardText(text: string): { applied: boolean; hash: string } {
    return this.applyRemoteText(text, undefined, 'android');
  }

  /**
   * Android から受信した PNG 画像を PC クリップボードへ適用し、ループ防止クールダウンを設定する。
   */
  applyRemoteImage(
    pngBuffer: Buffer,
    hash: string | undefined,
    origin: ClipboardOrigin
  ): { applied: boolean; hash: string } {
    const computedHash = hashClipboardBuffer(pngBuffer);
    const effectiveHash = hash && /^[0-9a-f]{64}$/i.test(hash) ? hash.toLowerCase() : computedHash;

    if (origin === 'pc') {
      return { applied: false, hash: effectiveHash };
    }
    if (!this.callbacks.getSettings().clipboardSyncEnabled) {
      return { applied: false, hash: effectiveHash };
    }
    if (pngBuffer.length === 0 || pngBuffer.length > CLIPBOARD_IMAGE_MAX_BYTES) {
      return { applied: false, hash: effectiveHash };
    }

    this.lastAppliedHash = computedHash;
    this.lastAppliedAt = this.now();
    this.lastImageHash = computedHash;
    this.adapter.writeImagePng(pngBuffer);

    this.recordHistory({
      id: crypto.randomUUID(),
      kind: 'image',
      origin,
      hash: computedHash,
      imageDataUrl: this.makeImagePreviewDataUrl(pngBuffer),
      byteLength: pngBuffer.length,
      ts: this.now()
    });

    return { applied: true, hash: computedHash };
  }

  /**
   * OTP 自動コピーなど、PC 側クリップボードに書き込むが Android へ再送しない内部コピー用。
   */
  applyLocalSilentText(text: string): string {
    const hash = hashClipboardText(text);
    this.lastAppliedHash = hash;
    this.lastAppliedAt = this.now();
    this.lastTextHash = hash;
    this.adapter.writeText(text);
    return hash;
  }

  /**
   * UI から指定テキストを即時クリップボード反映＆Android へ送信する。
   */
  async sendManualText(text: string): Promise<ClipboardHistoryItem> {
    const byteLength = Buffer.byteLength(text, 'utf8');
    if (!text || byteLength > CLIPBOARD_TEXT_MAX_BYTES) {
      throw new Error('送信テキストが空または 256KB を超えています。');
    }
    const hash = hashClipboardText(text);
    this.lastTextHash = hash;
    this.adapter.writeText(text);

    const item: ClipboardHistoryItem = {
      id: crypto.randomUUID(),
      kind: 'text',
      origin: 'pc',
      hash,
      text,
      byteLength,
      ts: this.now()
    };
    this.recordHistory(item);
    await this.callbacks.sendTextToAndroid(text, hash);
    return item;
  }
}
