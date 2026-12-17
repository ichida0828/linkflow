import crypto from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import selfsigned from 'selfsigned';
import {
  PAIR_TOKEN_TTL_MS,
  type SeamlessCursorSide,
  type SeamlessCursorTriggerMode
} from './protocol';
import type {
  AppSettings,
  PairedDeviceInfo,
  PublicPairedDevice,
  SeamlessCursorBackend
} from './types';

/** 1 台の PC にペアリングできるスマホ・タブレットの最大数 */
export const MAX_PAIRED_DEVICES = 5;

/** 6 台目をペアリングしようとしたときのエラー（画面にそのまま出せる日本語メッセージ） */
export class PairedDeviceLimitError extends Error {
  readonly code = 'device_limit_reached';
  constructor(max: number = MAX_PAIRED_DEVICES) {
    super(
      `ペアリングできる端末は最大 ${max} 台です。使っていない端末のペアリングを解除してから、もう一度お試しください。`
    );
    this.name = 'PairedDeviceLimitError';
  }
}

/** paired.dat（v2）の中身。旧形式は端末 1 台分のオブジェクトそのもの */
interface PairedFileV2 {
  version: 2;
  activeDeviceId: string | null;
  devices: PairedDeviceInfo[];
}

export const DEFAULT_SEAMLESS_CURSOR_HOTKEY = 'CommandOrControl+Alt+Right';
export const DEFAULT_RELAY_URL = 'https://linkflow-relay.linkflow.workers.dev';
// 以前の既定の中継 URL（ハッシュで保持）。保存済みの設定に残っていたら新しい既定へ置き換える
export const LEGACY_RELAY_URL_SHA256: readonly string[] = ['863beda35267889ceb8c5f05164700d7e44c701c46349227e875f68d2af87ac0'];

// 末尾の / を除いた URL の SHA-256 が旧既定のハッシュ一覧にあれば true
export function isLegacyRelayUrl(
  url: string,
  legacyHashes: readonly string[] = LEGACY_RELAY_URL_SHA256
): boolean {
  const hash = crypto
    .createHash('sha256')
    .update(url.trim().replace(/\/+$/, ''))
    .digest('hex');
  return legacyHashes.includes(hash);
}

export function createDefaultAppSettings(): AppSettings {
  const homeDir = os.homedir();
  return {
    photosDir: path.join(homeDir, 'Pictures', 'LinkFlow'),
    downloadsDir: path.join(homeDir, 'Downloads', 'LinkFlow'),
    autoCopyReceivedImages: true,
    openAtLogin: true,
    edgeDropEnabled: true,
    edgeDropSide: 'right',
    // 既定は右下（画面の下端）
    edgeDropVerticalPos: 100,
    edgeDropHeight: 180,
    relayEnabled: true,
    relayUrl: DEFAULT_RELAY_URL,
    adbSilentInstall: false,
    hotkeyEnabled: true,
    hotkey: 'CommandOrControl+Shift+S',
    meteredSyncMode: 'thumbnail_only',
    clipboardSyncEnabled: true,
    notificationMirrorEnabled: true,
    privacyMode: false,
    onboardingShown: false,
    autoCopyOtp: true,
    lowBatteryNotifyEnabled: true,
    allowRemotePowerControl: true,
    scrcpyPath: '',
    scrcpyAudioEnabled: false,
    seamlessCursorEnabled: true,
    seamlessCursorTriggerMode: 'edge_instant',
    seamlessCursorHotkey: DEFAULT_SEAMLESS_CURSOR_HOTKEY,
    seamlessCursorSide: 'right',
    seamlessCursorBackend: 'scrcpy_uhid',
    wirelessAdbAddress: ''
  };
}

export const DEFAULT_SETTINGS: AppSettings = createDefaultAppSettings();

function normalizeSeamlessCursorTriggerMode(value: unknown): SeamlessCursorTriggerMode {
  if (value === 'hotkey_only' || value === 'edge_dwell' || value === 'edge_instant') {
    return value;
  }
  return 'edge_instant';
}

function normalizeSeamlessCursorSide(value: unknown): SeamlessCursorSide {
  return value === 'left' ? 'left' : 'right';
}

function normalizeSeamlessCursorBackend(_value: unknown): SeamlessCursorBackend {
  return 'scrcpy_uhid';
}

function normalizeAppSettings(candidate: AppSettings): AppSettings {
  const normalized: AppSettings = { ...candidate };
  // 旧設定ファイル由来の manualTailscaleIp が残っていても安全に除去する
  delete (normalized as unknown as Record<string, unknown>).manualTailscaleIp;
  normalized.edgeDropSide = normalized.edgeDropSide === 'left' ? 'left' : 'right';
  normalized.edgeDropVerticalPos = clampNumber(normalized.edgeDropVerticalPos, 0, 100, 100);
  normalized.edgeDropHeight = clampNumber(normalized.edgeDropHeight, 80, 400, 180);
  normalized.relayEnabled =
    typeof normalized.relayEnabled === 'boolean' ? normalized.relayEnabled : true;
  normalized.relayUrl =
    typeof normalized.relayUrl === 'string' ? normalized.relayUrl.trim() : DEFAULT_RELAY_URL;
  if (isLegacyRelayUrl(normalized.relayUrl)) {
    normalized.relayUrl = DEFAULT_RELAY_URL;
  }
  normalized.seamlessCursorEnabled =
    typeof normalized.seamlessCursorEnabled === 'boolean' ? normalized.seamlessCursorEnabled : true;
  normalized.seamlessCursorTriggerMode = normalizeSeamlessCursorTriggerMode(
    normalized.seamlessCursorTriggerMode
  );
  normalized.seamlessCursorSide = normalizeSeamlessCursorSide(normalized.seamlessCursorSide);
  const rawHotkey =
    typeof normalized.seamlessCursorHotkey === 'string'
      ? normalized.seamlessCursorHotkey.trim()
      : '';
  normalized.seamlessCursorHotkey = rawHotkey || DEFAULT_SEAMLESS_CURSOR_HOTKEY;
  normalized.seamlessCursorBackend = normalizeSeamlessCursorBackend(
    normalized.seamlessCursorBackend
  );
  normalized.onboardingShown = typeof normalized.onboardingShown === 'boolean' ? normalized.onboardingShown : false;
  normalized.wirelessAdbAddress =
    typeof normalized.wirelessAdbAddress === 'string' ? normalized.wirelessAdbAddress.trim() : '';
  return normalized;
}

export interface PcIdentity {
  pcId: string;
  pcName: string;
  certPem: string;
  keyPem: string;
  certFingerprint: string;
}

interface ActivePairToken {
  token: string;
  expiresAt: number;
  used: boolean;
}

interface SafeStorageLike {
  isEncryptionAvailable(): boolean;
  encryptString(plainText: string): Buffer;
  decryptString(encrypted: Buffer): string;
}

/**
 * 実行環境が Electron で safeStorage が利用可能であれば取得する。
 * Node / Vitest 環境では null を返しローカル JSON フォールバックを使う。
 */
function resolveSafeStorage(): SafeStorageLike | null {
  try {
    if (!process.versions?.electron) return null;
    // eslint-disable-next-line @typescript-eslint/no-var-requires
    const electron = require('electron') as { safeStorage?: SafeStorageLike };
    if (electron?.safeStorage && electron.safeStorage.isEncryptionAvailable()) {
      return electron.safeStorage;
    }
  } catch {
    // Electron 外では利用不可
  }
  return null;
}

/**
 * DER バイト列から SHA-256 フィンガープリント（コロンなし小文字64桁 hex）を算出する。
 */
export function computeCertFingerprintFromDer(der: Buffer): string {
  return crypto.createHash('sha256').update(der).digest('hex').toLowerCase();
}

/**
 * PEM 形式 X.509 証明書から DER SHA-256 フィンガープリント（小文字64桁 hex）を算出する。
 */
export function computeCertFingerprintFromPem(certPem: string): string {
  const x509 = new crypto.X509Certificate(certPem);
  return computeCertFingerprintFromDer(Buffer.from(x509.raw));
}

/**
 * 2つの文字列をタイミング攻撃耐性ありで比較する。
 */
export function constantTimeEqual(a: string, b: string): boolean {
  const bufA = Buffer.from(a, 'utf8');
  const bufB = Buffer.from(b, 'utf8');
  if (bufA.length !== bufB.length) return false;
  return crypto.timingSafeEqual(bufA, bufB);
}

/**
 * Authorization: Bearer <token> ヘッダを検証する。
 */
export function verifyBearerHeader(
  authHeader: string | string[] | undefined,
  expectedToken: string | null | undefined
): boolean {
  if (!expectedToken || !authHeader) return false;
  const raw = Array.isArray(authHeader) ? authHeader[0] : authHeader;
  if (typeof raw !== 'string') return false;
  const match = /^Bearer\s+([0-9a-fA-F]{64})$/.exec(raw.trim());
  if (!match) return false;
  return constantTimeEqual(match[1].toLowerCase(), expectedToken.toLowerCase());
}

/**
 * 自己署名 X.509 証明書（RSA-2048）を生成する。
 */
export function generateSelfSignedCert(pcId: string): { certPem: string; keyPem: string; certFingerprint: string } {
  const attrs = [{ name: 'commonName', value: `linkflow-pc-${pcId}` }];
  const generated = selfsigned.generate(attrs, {
    keySize: 2048,
    algorithm: 'sha256',
    days: 3650
  });
  const certFingerprint = computeCertFingerprintFromPem(generated.cert);
  return {
    certPem: generated.cert,
    keyPem: generated.private,
    certFingerprint
  };
}

/**
 * ペアリング済み端末情報から秘密値（authToken）を除いた公開情報を返す。
 */
export function toPublicPairedDevice(info: PairedDeviceInfo | null): PublicPairedDevice | null {
  if (!info) return null;
  return {
    deviceId: info.deviceId,
    deviceName: info.deviceName,
    androidPort: info.androidPort,
    androidCertFingerprint: info.androidCertFingerprint,
    lastLanIp: info.lastLanIp,
    pairedAt: info.pairedAt,
    adbSerial: info.adbSerial ?? null
  };
}

/**
 * Authorization ヘッダから Bearer トークン（64桁 hex・小文字）を取り出す。形式が違えば null。
 */
export function extractBearerToken(authHeader: string | string[] | undefined): string | null {
  if (!authHeader) return null;
  const raw = Array.isArray(authHeader) ? authHeader[0] : authHeader;
  if (typeof raw !== 'string') return null;
  const match = /^Bearer\s+([0-9a-fA-F]{64})$/.exec(raw.trim());
  return match ? match[1].toLowerCase() : null;
}

/** 保存データ 1 件分を検証して PairedDeviceInfo にそろえる（壊れた項目は null） */
function normalizePairedDevice(
  loaded: (Partial<PairedDeviceInfo> & { tailscaleIp?: unknown }) | null | undefined
): PairedDeviceInfo | null {
  if (!loaded || typeof loaded !== 'object') return null;
  if (typeof loaded.deviceId !== 'string' || !loaded.deviceId) return null;
  if (typeof loaded.authToken !== 'string' || !loaded.authToken) return null;
  return {
    deviceId: loaded.deviceId,
    deviceName: typeof loaded.deviceName === 'string' ? loaded.deviceName : loaded.deviceId,
    androidPort: typeof loaded.androidPort === 'number' ? loaded.androidPort : 51821,
    androidCertFingerprint:
      typeof loaded.androidCertFingerprint === 'string' ? loaded.androidCertFingerprint : '',
    lastLanIp: typeof loaded.lastLanIp === 'string' ? loaded.lastLanIp : null,
    authToken: loaded.authToken,
    pairedAt: typeof loaded.pairedAt === 'number' ? loaded.pairedAt : 0,
    ...(typeof loaded.adbSerial === 'string' && loaded.adbSerial
      ? { adbSerial: loaded.adbSerial }
      : {})
  };
}

export interface SecurityManagerOptions {
  storageDir: string;
  pcName?: string;
  safeStorageOverride?: SafeStorageLike | null;
  defaultSettings?: Partial<AppSettings>;
}

/**
 * PC 証明書・ペアリング情報・ワンタイム pairToken・設定の永続管理を行うクラス。
 */
export class SecurityManager {
  private readonly storageDir: string;
  private readonly pcName: string;
  private readonly safeStorage: SafeStorageLike | null;
  private readonly defaultSettings: AppSettings;

  private identity: PcIdentity | null = null;
  /** ペアリング済み端末の一覧（null は未読み込み） */
  private pairedDevices: PairedDeviceInfo[] | null = null;
  private activeDeviceId: string | null = null;
  private settings: AppSettings | null = null;
  private activePairToken: ActivePairToken | null = null;

  constructor(options: SecurityManagerOptions) {
    this.storageDir = options.storageDir;
    this.pcName = options.pcName ?? os.hostname();
    this.safeStorage =
      options.safeStorageOverride !== undefined ? options.safeStorageOverride : resolveSafeStorage();

    this.defaultSettings = normalizeAppSettings({
      ...createDefaultAppSettings(),
      ...options.defaultSettings
    });

    fs.mkdirSync(this.storageDir, { recursive: true });
  }

  private get identityFilePath(): string {
    return path.join(this.storageDir, 'identity.dat');
  }

  private get pairedFilePath(): string {
    return path.join(this.storageDir, 'paired.dat');
  }

  private get settingsFilePath(): string {
    return path.join(this.storageDir, 'settings.json');
  }

  private writeProtectedJson(filePath: string, data: unknown): void {
    const json = JSON.stringify(data, null, 2);
    if (this.safeStorage) {
      const encrypted = this.safeStorage.encryptString(json);
      const envelope = JSON.stringify({ encrypted: true, payload: encrypted.toString('base64') });
      fs.writeFileSync(filePath, envelope, { encoding: 'utf8', mode: 0o600 });
    } else {
      const envelope = JSON.stringify({ encrypted: false, payload: data }, null, 2);
      fs.writeFileSync(filePath, envelope, { encoding: 'utf8', mode: 0o600 });
    }
  }

  private readProtectedJson<T>(filePath: string): T | null {
    if (!fs.existsSync(filePath)) return null;
    const raw = fs.readFileSync(filePath, 'utf8');
    const parsed = JSON.parse(raw) as { encrypted?: boolean; payload?: unknown };
    if (parsed.encrypted) {
      if (!this.safeStorage || typeof parsed.payload !== 'string') {
        throw new Error('safeStorage が利用できないため暗号化データを復号できません。');
      }
      const decrypted = this.safeStorage.decryptString(Buffer.from(parsed.payload, 'base64'));
      return JSON.parse(decrypted) as T;
    }
    return (parsed.payload ?? null) as T | null;
  }

  /**
   * PC 固有 ID と自己署名証明書を読み込むか初回生成して永続化する。
   */
  getOrCreateIdentity(): PcIdentity {
    if (this.identity) return this.identity;

    try {
      const loaded = this.readProtectedJson<PcIdentity>(this.identityFilePath);
      if (loaded && loaded.pcId && loaded.certPem && loaded.keyPem && loaded.certFingerprint) {
        this.identity = {
          ...loaded,
          pcName: this.pcName
        };
        return this.identity;
      }
    } catch {
      // 読み込み失敗時は再生成する
    }

    const pcId = crypto.randomUUID();
    const { certPem, keyPem, certFingerprint } = generateSelfSignedCert(pcId);
    const created: PcIdentity = {
      pcId,
      pcName: this.pcName,
      certPem,
      keyPem,
      certFingerprint
    };
    this.writeProtectedJson(this.identityFilePath, created);
    this.identity = created;
    return created;
  }

  /**
   * 5分有効・1回限りの pairToken（32byte hex = 64文字）を発行する。
   */
  issuePairToken(now = Date.now()): { token: string; expiresAt: number } {
    const token = crypto.randomBytes(32).toString('hex');
    const expiresAt = now + PAIR_TOKEN_TTL_MS;
    this.activePairToken = {
      token,
      expiresAt,
      used: false
    };
    return { token, expiresAt };
  }

  /**
   * pairToken を検証し、有効かつ未使用であれば消費して true を返す。
   */
  consumePairToken(candidate: string, now = Date.now()): boolean {
    if (!this.activePairToken) return false;
    if (typeof candidate !== 'string' || !/^[0-9a-fA-F]{64}$/.test(candidate)) {
      return false;
    }

    const active = this.activePairToken;
    if (active.used || now > active.expiresAt) {
      return false;
    }

    const matched = constantTimeEqual(candidate.toLowerCase(), active.token.toLowerCase());
    if (!matched) {
      return false;
    }

    // 1回限りのため即座に使用済みにする
    active.used = true;
    return true;
  }

  /**
   * 256bit (64hex) の authToken を新規生成する。
   */
  generateAuthToken(): string {
    return crypto.randomBytes(32).toString('hex');
  }

  /**
   * paired.dat を読み込む（キャッシュ済みならそれを返す）。
   * 旧形式（端末 1 台分だけのオブジェクト）は v2 へ自動移行して書き直す。
   * 旧バージョン保存データに tailscaleIp が残っていても安全に読み込む。
   */
  private loadPairedState(): PairedDeviceInfo[] {
    if (this.pairedDevices) return this.pairedDevices;
    let loaded: unknown;
    try {
      loaded = this.readProtectedJson<unknown>(this.pairedFilePath);
    } catch {
      // 読み込み失敗時は空として扱う（キャッシュしない＝次回また読み直す）
      return [];
    }
    if (!loaded || typeof loaded !== 'object') {
      this.pairedDevices = [];
      this.activeDeviceId = null;
      return this.pairedDevices;
    }

    const record = loaded as Partial<PairedFileV2> & Partial<PairedDeviceInfo>;
    if (record.version === 2 && Array.isArray(record.devices)) {
      const devices: PairedDeviceInfo[] = [];
      for (const raw of record.devices) {
        const normalized = normalizePairedDevice(raw);
        if (normalized && !devices.some((d) => d.deviceId === normalized.deviceId)) {
          devices.push(normalized);
        }
      }
      this.pairedDevices = devices.slice(0, MAX_PAIRED_DEVICES);
      this.activeDeviceId =
        typeof record.activeDeviceId === 'string' &&
        this.pairedDevices.some((d) => d.deviceId === record.activeDeviceId)
          ? record.activeDeviceId
          : (this.pairedDevices[0]?.deviceId ?? null);
      return this.pairedDevices;
    }

    // 旧形式: 端末 1 台分 → v2 へ移行（既存のペアリングは失わない）
    const legacy = normalizePairedDevice(record);
    this.pairedDevices = legacy ? [legacy] : [];
    this.activeDeviceId = legacy ? legacy.deviceId : null;
    if (legacy) {
      try {
        this.persistPairedState();
      } catch {
        // 書き込めなくてもメモリ上では移行済みとして動く（次の保存時に v2 になる）
      }
    }
    return this.pairedDevices;
  }

  private persistPairedState(): void {
    const devices = this.pairedDevices ?? [];
    if (devices.length === 0) {
      if (fs.existsSync(this.pairedFilePath)) {
        fs.unlinkSync(this.pairedFilePath);
      }
      return;
    }
    const data: PairedFileV2 = {
      version: 2,
      activeDeviceId: this.activeDeviceId,
      devices
    };
    this.writeProtectedJson(this.pairedFilePath, data);
  }

  /**
   * ペアリング済みの全端末を返す（保存順）。
   */
  getPairedDevices(): PairedDeviceInfo[] {
    return [...this.loadPairedState()];
  }

  /**
   * アクティブ端末（操作系の対象）の ID。未ペアリングなら null。
   */
  getActiveDeviceId(): string | null {
    const devices = this.loadPairedState();
    if (devices.length === 0) return null;
    if (this.activeDeviceId && devices.some((d) => d.deviceId === this.activeDeviceId)) {
      return this.activeDeviceId;
    }
    return devices[0].deviceId;
  }

  /**
   * ペアリング済み端末情報を取得する。複数端末のときは「アクティブ端末」を返す（後方互換）。
   */
  getPairedDevice(): PairedDeviceInfo | null {
    const devices = this.loadPairedState();
    const activeId = this.getActiveDeviceId();
    return devices.find((d) => d.deviceId === activeId) ?? null;
  }

  getPairedDeviceById(deviceId: string): PairedDeviceInfo | null {
    return this.loadPairedState().find((d) => d.deviceId === deviceId) ?? null;
  }

  /**
   * authToken から端末を特定する。全端末を定数時間で照合する（途中で打ち切らない）。
   */
  findPairedDeviceByToken(token: string | null | undefined): PairedDeviceInfo | null {
    if (!token || typeof token !== 'string') return null;
    const candidate = token.toLowerCase();
    let found: PairedDeviceInfo | null = null;
    for (const device of this.loadPairedState()) {
      if (constantTimeEqual(candidate, device.authToken.toLowerCase()) && !found) {
        found = device;
      }
    }
    return found;
  }

  /**
   * このスマホ・タブレットをペアリングできるか（既に登録済みの端末の再ペアリング、または空きがある）。
   */
  canPairDevice(deviceId: string): boolean {
    const devices = this.loadPairedState();
    return devices.some((d) => d.deviceId === deviceId) || devices.length < MAX_PAIRED_DEVICES;
  }

  /**
   * ペアリング済み端末情報を保存する。同じ deviceId は上書きし、新しい端末は追加する（最大 5 台）。
   * アクティブ端末が無いときは、保存した端末をアクティブにする。
   */
  savePairedDevice(info: PairedDeviceInfo): void {
    const devices = this.loadPairedState();
    const normalized: PairedDeviceInfo = {
      deviceId: info.deviceId,
      deviceName: info.deviceName,
      androidPort: info.androidPort,
      androidCertFingerprint: info.androidCertFingerprint,
      lastLanIp: info.lastLanIp ?? null,
      authToken: info.authToken,
      pairedAt: info.pairedAt,
      ...(info.adbSerial ? { adbSerial: info.adbSerial } : {})
    };
    const index = devices.findIndex((d) => d.deviceId === normalized.deviceId);
    if (index >= 0) {
      devices[index] = normalized;
    } else {
      if (devices.length >= MAX_PAIRED_DEVICES) {
        throw new PairedDeviceLimitError();
      }
      devices.push(normalized);
    }
    if (!this.activeDeviceId || !devices.some((d) => d.deviceId === this.activeDeviceId)) {
      this.activeDeviceId = normalized.deviceId;
    }
    this.pairedDevices = devices;
    this.persistPairedState();
  }

  /**
   * アクティブ端末を切り替える。未登録の ID なら false。
   */
  setActiveDevice(deviceId: string): boolean {
    const devices = this.loadPairedState();
    if (!devices.some((d) => d.deviceId === deviceId)) return false;
    if (this.activeDeviceId === deviceId) return true;
    this.activeDeviceId = deviceId;
    this.persistPairedState();
    return true;
  }

  /**
   * ペアリング情報を更新する（LAN IP / ポート番号など）。deviceId を省略するとアクティブ端末。
   */
  updatePairedDeviceNetwork(
    patch: {
      lastLanIp?: string | null;
      androidPort?: number;
    },
    deviceId?: string
  ): PairedDeviceInfo | null {
    const current = deviceId ? this.getPairedDeviceById(deviceId) : this.getPairedDevice();
    if (!current) return null;
    const updated: PairedDeviceInfo = {
      ...current,
      lastLanIp: patch.lastLanIp !== undefined ? patch.lastLanIp : current.lastLanIp,
      androidPort: patch.androidPort !== undefined ? patch.androidPort : current.androidPort
    };
    this.savePairedDevice(updated);
    return updated;
  }

  /**
   * 指定した端末のペアリングだけを解除する。アクティブ端末だった場合は残りの先頭へ移す。
   */
  removePairedDevice(deviceId: string): boolean {
    const devices = this.loadPairedState();
    const remaining = devices.filter((d) => d.deviceId !== deviceId);
    if (remaining.length === devices.length) return false;
    this.pairedDevices = remaining;
    if (this.activeDeviceId === deviceId || !remaining.some((d) => d.deviceId === this.activeDeviceId)) {
      this.activeDeviceId = remaining[0]?.deviceId ?? null;
    }
    this.persistPairedState();
    return true;
  }

  /**
   * すべてのペアリングを解除して永続ファイルを削除する。
   */
  clearPairedDevice(): void {
    this.pairedDevices = [];
    this.activeDeviceId = null;
    if (fs.existsSync(this.pairedFilePath)) {
      fs.unlinkSync(this.pairedFilePath);
    }
  }

  /**
   * 設定を読み込む。未保存なら既定値を返す。
   */
  getSettings(): AppSettings {
    if (this.settings) return { ...this.settings };
    try {
      if (fs.existsSync(this.settingsFilePath)) {
        const parsed = JSON.parse(fs.readFileSync(this.settingsFilePath, 'utf8')) as Partial<AppSettings>;
        this.settings = normalizeAppSettings({ ...this.defaultSettings, ...parsed });
        return { ...this.settings };
      }
    } catch {
      // 読み込みエラー時は既定値へフォールバック
    }
    this.settings = { ...this.defaultSettings };
    return { ...this.settings };
  }

  /**
   * 設定を部分更新して永続化する。
   */
  updateSettings(partial: Partial<AppSettings>): AppSettings {
    const current = this.getSettings();
    const next = normalizeAppSettings({ ...current, ...partial });
    this.settings = next;
    fs.writeFileSync(this.settingsFilePath, JSON.stringify(next, null, 2), 'utf8');
    return { ...next };
  }
}

function clampNumber(value: number, min: number, max: number, fallback: number): number {
  if (typeof value !== 'number' || !Number.isFinite(value)) return fallback;
  return Math.max(min, Math.min(max, Math.round(value)));
}
