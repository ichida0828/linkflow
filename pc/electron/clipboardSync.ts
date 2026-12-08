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

export interface ClipboardImageSnapshot {
  fingerprint: string;
  toPng: () => Buffer | null;
}

export interface ClipboardAdapter {
  readText(): string;
  writeText(text: string): void;
  readImagePng(): Buffer | null;
  writeImagePng(pngBuffer: Buffer): void;
  /**
   * 画像が載っているかの軽量判定（任意）。
   * false のときだけ画像なしと見なし、読み取りとハッシュ計算を省く。
   */
  hasImage?(): boolean;
  /**
   * PNG 圧縮なしで画像の変化だけを判定するための軽量スナップショット（任意）。
   * fingerprint が変わったときだけ toPng() を呼ぶ。
   */
  readImageSnapshot?(): ClipboardImageSnapshot | null;
}

/**
 * clipboard.availableFormats() の結果から画像の有無を判定する。
 * 形式一覧が空（判定不能）の場合は安全側で true を返し、従来どおり readImagePng に委ねる。
 */
export function formatsIndicateImage(formats: readonly string[]): boolean {
  if (formats.length === 0) return true;
  return formats.some((f) => f.startsWith('image/'));
}

/**
 * クリップボード監視タイマーを稼働させるべきか判定する。
 * スリープ中・機能無効・全接続断のときは監視を止めて待機負荷を抑える。
 */
export function shouldRunClipboardPolling(params: {
  clipboardSyncEnabled: boolean;
  isConnected: boolean;
  isSuspended: boolean;
  isScreenLocked?: boolean;
}): boolean {
  return (
    !params.isSuspended &&
    params.isScreenLocked !== true &&
    params.clipboardSyncEnabled &&
    params.isConnected
  );
}

/**
 * 電源状態（バッテリー駆動か AC 電源か）と無操作時間からクリップボード監視間隔を決める。
 */
export function resolveClipboardPollIntervalMs(params: {
  baseIntervalMs: number;
  onBattery: boolean;
  idleTimeSec: number;
  idleThresholdSec?: number;
  batteryIntervalMs?: number;
  idleIntervalMs?: number;
}): number {
  const idleThresholdSec = params.idleThresholdSec ?? 60;
  if (params.idleTimeSec >= idleThresholdSec) {
    return params.idleIntervalMs ?? 3000;
  }
  if (params.onBattery) {
    return params.batteryIntervalMs ?? 1500;
  }
  return params.baseIntervalMs;
}

interface ElectronNativeImageLike {
  isEmpty(): boolean;
  getSize?(): { width: number; height: number };
  toBitmap?(): Buffer;
  toPNG(): Buffer;
  resize(opts: { width: number }): { toDataURL(): string };
  toDataURL(): string;
}

interface ElectronClipboardModules {
  clipboard: {
    readText(): string;
    writeText(text: string): void;
    readImage(): ElectronNativeImageLike;
    writeImage(img: unknown): void;
    availableFormats(): string[];
  };
  nativeImage: {
    createFromBuffer(buf: Buffer): ElectronNativeImageLike;
  };
}

let cachedElectronClipboard: ElectronClipboardModules | null | undefined;

function resolveElectronClipboard(): ElectronClipboardModules | null {
  if (cachedElectronClipboard !== undefined) {
    return cachedElectronClipboard;
  }
  try {
    if (!process.versions?.electron) {
      cachedElectronClipboard = null;
      return null;
    }
    // eslint-disable-next-line @typescript-eslint/no-var-requires
    cachedElectronClipboard = require('electron') as ElectronClipboardModules;
    return cachedElectronClipboard;
  } catch {
    cachedElectronClipboard = null;
    return null;
  }
}

function computeBitmapFingerprint(img: ElectronNativeImageLike): string | null {
  if (typeof img.toBitmap === 'function' && typeof img.getSize === 'function') {
    const size = img.getSize();
    const bitmap = img.toBitmap();
    return crypto
      .createHash('sha256')
      .update(`${size.width}x${size.height}:`)
      .update(bitmap)
      .digest('hex');
  }
  return null;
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

  readImageSnapshot(): ClipboardImageSnapshot | null {
    const mod = resolveElectronClipboard();
    if (!mod) return null;
    const img = mod.clipboard.readImage();
    if (img.isEmpty()) return null;

    const bitmapFp = computeBitmapFingerprint(img);
    if (bitmapFp) {
      let cachedPng: Buffer | null | undefined;
      return {
        fingerprint: bitmapFp,
        toPng: () => {
          if (cachedPng !== undefined) return cachedPng;
          const png = img.toPNG();
          cachedPng = png.length > 0 ? png : null;
          return cachedPng;
        }
      };
    }

    const png = img.toPNG();
    if (png.length === 0) return null;
    return {
      fingerprint: hashClipboardBuffer(png),
      toPng: () => png
    };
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
  /** 次回ポーリング間隔を動的に決定するコールバック（電源・アイドル連動用） */
  getPollIntervalMs?: () => number;
  /** readImageSnapshot 対応時に同一画像の指紋を再確認する最小間隔（ms） */
  imageRecheckIntervalMs?: number;
  cooldownMs?: number;
  now?: () => number;
  makeImagePreviewDataUrl?: (pngBuffer: Buffer) => string | undefined;
}

const MAX_CLIPBOARD_HISTORY = 20;
const DEFAULT_IMAGE_RECHECK_INTERVAL_MS = 1500;

/**
 * 500ms 間隔の双方向クリップボード監視・ループ防止・履歴管理を行うクラス。
 * readImageSnapshot に対応したアダプターでは、画像指紋（生ビットマップ）が変化したときだけ
 * 高コストな PNG 圧縮と履歴・送信を行う。
 */
export class ClipboardSyncManager {
  private readonly adapter: ClipboardAdapter;
  private readonly pollIntervalMs: number;
  private readonly getPollIntervalMs?: () => number;
  private readonly imageRecheckIntervalMs: number;
  private readonly cooldownMs: number;
  private readonly callbacks: ClipboardSyncCallbacks;
  private readonly now: () => number;
  private readonly makeImagePreviewDataUrl: (pngBuffer: Buffer) => string | undefined;

  private pollTimer: NodeJS.Timeout | null = null;
  private running = false;
  private pollingInFlight = false;
  private lastTextHash: string | null = null;
  private lastImageHash: string | null = null;
  private lastImageFingerprint: string | null = null;
  private lastImageCheckedAt = 0;
  private lastHadImage = false;
  private lastAppliedHash: string | null = null;
  private lastAppliedAt = 0;
  private history: ClipboardHistoryItem[] = [];

  constructor(callbacks: ClipboardSyncCallbacks, options: ClipboardSyncOptions = {}) {
    this.callbacks = callbacks;
    this.adapter = options.adapter ?? new ElectronClipboardAdapter();
    this.pollIntervalMs = options.pollIntervalMs ?? 500;
    this.getPollIntervalMs = options.getPollIntervalMs;
    this.imageRecheckIntervalMs =
      options.imageRecheckIntervalMs ??
      (this.adapter.readImageSnapshot ? DEFAULT_IMAGE_RECHECK_INTERVAL_MS : 0);
    this.cooldownMs = options.cooldownMs ?? CLIPBOARD_LOOP_COOLDOWN_MS;
    this.now = options.now ?? (() => Date.now());
    this.makeImagePreviewDataUrl = options.makeImagePreviewDataUrl ?? defaultMakeImagePreviewDataUrl;
  }

  getHistory(): ClipboardHistoryItem[] {
    return [...this.history];
  }

  isRunning(): boolean {
    return this.running;
  }

  private scheduleNextPoll(): void {
    if (!this.running) return;
    if (this.pollTimer) {
      clearTimeout(this.pollTimer);
      this.pollTimer = null;
    }
    const rawInterval = this.getPollIntervalMs?.() ?? this.pollIntervalMs;
    const delayMs = Number.isFinite(rawInterval)
      ? Math.max(10, Math.round(rawInterval))
      : this.pollIntervalMs;
    this.pollTimer = setTimeout(() => {
      this.pollTimer = null;
      void this.pollOnce().finally(() => {
        this.scheduleNextPoll();
      });
    }, delayMs);
  }

  /**
   * 電源状態やロック状態が変わった際、次回待機時間を即座に組み直す。
   */
  refreshSchedule(): void {
    if (!this.running || this.pollingInFlight) return;
    this.scheduleNextPoll();
  }

  /**
   * 現在のクリップボードを初期ベースラインとして取り込み、ポーリングを開始する。
   */
  start(): void {
    if (this.running) return;
    this.running = true;
    this.captureBaseline();
    this.scheduleNextPoll();
  }

  stop(): void {
    this.running = false;
    if (this.pollTimer) {
      clearTimeout(this.pollTimer);
      this.pollTimer = null;
    }
  }

  private checkHasImage(): boolean {
    if (!this.adapter.hasImage) return true;
    try {
      return this.adapter.hasImage();
    } catch {
      // 判定に失敗したら従来どおり読み取りに進む
      return true;
    }
  }

  private clearImageBaseline(): void {
    this.lastHadImage = false;
    this.lastImageHash = null;
    this.lastImageFingerprint = null;
    this.lastImageCheckedAt = this.now();
  }

  /**
   * 現在のクリップボード状態を未送信のままベースラインとして記録する。
   */
  captureBaseline(): void {
    const text = this.adapter.readText();
    this.lastTextHash =
      text && Buffer.byteLength(text, 'utf8') <= CLIPBOARD_TEXT_MAX_BYTES ? hashClipboardText(text) : null;
    this.syncCurrentImageBaseline();
  }

  /**
   * 現在のクリップボード画像の指紋だけを未送信ベースラインとして記録する。
   * 受信画像や写真トレイ画像を PC クリップボードへコピーした直後の再圧縮・再送ループを防ぐ。
   */
  syncCurrentImageBaseline(): void {
    if (!this.checkHasImage()) {
      this.clearImageBaseline();
      return;
    }
    const ts = this.now();
    if (this.adapter.readImageSnapshot) {
      const snap = this.adapter.readImageSnapshot();
      if (!snap) {
        this.clearImageBaseline();
        return;
      }
      this.lastHadImage = true;
      this.lastImageFingerprint = snap.fingerprint;
      this.lastImageCheckedAt = ts;
      return;
    }

    const png = this.adapter.readImagePng();
    if (png && png.length > 0 && png.length <= CLIPBOARD_IMAGE_MAX_BYTES) {
      this.lastHadImage = true;
      this.lastImageHash = hashClipboardBuffer(png);
      this.lastImageCheckedAt = ts;
    } else {
      this.clearImageBaseline();
    }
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

  private async processImagePng(png: Buffer, settings: AppSettings): Promise<void> {
    if (png.length === 0 || png.length > CLIPBOARD_IMAGE_MAX_BYTES) return;
    const hash = hashClipboardBuffer(png);
    if (hash === this.lastImageHash) return;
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

      // 同期 OFF 中は画像読み取り・ビットマップ指紋計算を完全にスキップする
      if (!settings.clipboardSyncEnabled) {
        return;
      }

      // 画像形式が無いと分かれば高コストな読み取りを省く
      if (!this.checkHasImage()) {
        this.clearImageBaseline();
        return;
      }

      const now = this.now();
      if (this.adapter.readImageSnapshot) {
        if (
          this.lastHadImage &&
          this.lastImageFingerprint !== null &&
          this.imageRecheckIntervalMs > 0 &&
          now - this.lastImageCheckedAt < this.imageRecheckIntervalMs
        ) {
          return;
        }
        const snap = this.adapter.readImageSnapshot();
        if (!snap) {
          this.clearImageBaseline();
          return;
        }
        this.lastHadImage = true;
        this.lastImageCheckedAt = now;
        if (snap.fingerprint === this.lastImageFingerprint) {
          return;
        }
        this.lastImageFingerprint = snap.fingerprint;
        const png = snap.toPng();
        if (png) {
          await this.processImagePng(png, settings);
        }
        return;
      }

      const png = this.adapter.readImagePng();
      if (png && png.length > 0) {
        this.lastHadImage = true;
        this.lastImageCheckedAt = now;
        await this.processImagePng(png, settings);
      } else {
        this.clearImageBaseline();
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
    if (this.adapter.readImageSnapshot) {
      const snap = this.adapter.readImageSnapshot();
      this.lastHadImage = snap !== null;
      this.lastImageFingerprint = snap?.fingerprint ?? null;
      this.lastImageCheckedAt = this.now();
    } else {
      this.lastHadImage = true;
      this.lastImageCheckedAt = this.now();
    }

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
