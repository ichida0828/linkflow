import path from 'node:path';

/** LinkFlow 通信プロトコル定数（Phase 1 / v1） */
export const PROTOCOL_VERSION = 1 as const;
export const PC_SERVER_PORT = 51820;
export const ANDROID_SERVER_PORT = 51821;
export const MDNS_SERVICE_TYPE = 'linkflow';
export const PAIR_TOKEN_TTL_MS = 5 * 60 * 1000; // 5分
export const WS_KEEPALIVE_INTERVAL_MS = 15 * 1000; // 15秒

export type TransferKind = 'photo' | 'file' | 'apk';
export type TransportType = 'lan' | 'tethering' | 'tailscale';

/** QR ペアリング URI 内のペイロード */
export interface PairingQrPayload {
  v: 1;
  pcId: string;
  pcName: string;
  hosts: string[];
  port: number;
  pairToken: string;
  certFingerprint: string;
}

/** POST /api/pair リクエストボディ */
export interface PairRequest {
  pairToken: string;
  deviceId: string;
  deviceName: string;
  androidPort: number;
  androidCertFingerprint: string;
  tailscaleIp: string | null;
}

/** POST /api/pair レスポンスボディ */
export interface PairResponse {
  authToken: string;
  pcId: string;
  pcName: string;
  pcTailscaleIp: string | null;
}

/** GET /api/health レスポンスボディ */
export interface HealthResponse {
  service: 'linkflow';
  role: 'pc' | 'android';
  deviceId: string;
  deviceName: string;
  protocolVersion: 1;
}

/** POST /api/knock リクエストボディ */
export interface KnockRequest {
  pcHosts: string[];
  pcPort: number;
}

/** POST /api/knock レスポンスボディ */
export interface KnockResponse {
  ok: boolean;
  androidPort: number;
  tailscaleIp: string | null;
}

/** POST /api/upload レスポンスボディ */
export interface UploadResponse {
  ok: boolean;
  transferId: string;
  savedPath: string;
}

/** POST /api/open-url リクエストボディ */
export interface OpenUrlRequest {
  url: string;
}

/** POST /api/open-url レスポンスボディ */
export interface OpenUrlResponse {
  ok: boolean;
  url: string;
}

/** Android 写真メタデータ */
export interface PhotoItem {
  id: string;
  name: string;
  mimeType: string;
  size: number;
  takenAt: number;
  width: number;
  height: number;
}

/** GET /api/photos/recent レスポンスボディ */
export interface RecentPhotosResponse {
  isMetered: boolean;
  items: PhotoItem[];
}

/** WebSocket メッセージ定義（wss://<pc>:51820/ws） */
export interface WsHelloMessage {
  type: 'hello';
  deviceId: string;
  deviceName: string;
  transport: TransportType;
  isMetered: boolean;
  androidPort: number;
  tailscaleIp: string | null;
}

export interface WsNetworkStatusMessage {
  type: 'network_status';
  transport: TransportType;
  isMetered: boolean;
  tailscaleIp: string | null;
}

export interface WsPhotoAddedMessage {
  type: 'photo_added';
  item: PhotoItem;
}

export interface WsOpenUrlMessage {
  type: 'open_url';
  url: string;
}

export interface WsPingMessage {
  type: 'ping';
  ts: number;
}

export interface WsPongMessage {
  type: 'pong';
  ts: number;
}

export type WsMessage =
  | WsHelloMessage
  | WsNetworkStatusMessage
  | WsPhotoAddedMessage
  | WsOpenUrlMessage
  | WsPingMessage
  | WsPongMessage;

/**
 * 証明書フィンガープリントが「コロンなし小文字64桁 hex」形式か検証する。
 */
export function isValidCertFingerprint(fp: string): boolean {
  return typeof fp === 'string' && /^[0-9a-f]{64}$/.test(fp);
}

/**
 * http:// または https:// スキームの安全な URL のみを許可するバリデータ。
 */
export function isValidHttpUrl(rawUrl: string): boolean {
  if (typeof rawUrl !== 'string') return false;
  const trimmed = rawUrl.trim();
  if (trimmed.length === 0 || trimmed.length > 4096) return false;
  // 制御文字が含まれる URL は拒否する
  if (/[\u0000-\u001f\u007f]/.test(trimmed)) return false;

  try {
    const parsed = new URL(trimmed);
    return (
      (parsed.protocol === 'http:' || parsed.protocol === 'https:') &&
      parsed.hostname.length > 0
    );
  } catch {
    return false;
  }
}

/**
 * ペアリング用 URI (`linkflow://pair?data=<base64url>`) をエンコードする。
 */
export function encodePairingUri(payload: PairingQrPayload): string {
  const json = JSON.stringify(payload);
  const encoded = Buffer.from(json, 'utf8').toString('base64url');
  return `linkflow://pair?data=${encoded}`;
}

/**
 * ペアリング用 URI (`linkflow://pair?data=<base64url>`) をデコード・検証する。
 */
export function decodePairingUri(uri: string): PairingQrPayload {
  let parsedUrl: URL;
  try {
    parsedUrl = new URL(uri);
  } catch {
    throw new Error('ペアリング URI の形式が不正です。');
  }

  if (parsedUrl.protocol !== 'linkflow:' || parsedUrl.hostname !== 'pair') {
    throw new Error('ペアリング URI のスキームまたはホストが不正です。');
  }

  const data = parsedUrl.searchParams.get('data');
  if (!data) {
    throw new Error('ペアリング URI に data パラメータがありません。');
  }

  let parsed: unknown;
  try {
    const jsonText = Buffer.from(data, 'base64url').toString('utf8');
    parsed = JSON.parse(jsonText);
  } catch {
    throw new Error('ペアリングデータの Base64URL/JSON デコードに失敗しました。');
  }

  if (!parsed || typeof parsed !== 'object') {
    throw new Error('ペアリングペイロードがオブジェクトではありません。');
  }

  const obj = parsed as Record<string, unknown>;
  if (
    obj.v !== 1 ||
    typeof obj.pcId !== 'string' ||
    !obj.pcId ||
    typeof obj.pcName !== 'string' ||
    !obj.pcName ||
    !Array.isArray(obj.hosts) ||
    !obj.hosts.every((h) => typeof h === 'string' && h.length > 0) ||
    typeof obj.port !== 'number' ||
    !Number.isInteger(obj.port) ||
    obj.port < 1 ||
    obj.port > 65535 ||
    typeof obj.pairToken !== 'string' ||
    !/^[0-9a-f]{64}$/i.test(obj.pairToken) ||
    typeof obj.certFingerprint !== 'string' ||
    !isValidCertFingerprint(obj.certFingerprint)
  ) {
    throw new Error('ペアリングペイロードの必須項目が不正です。');
  }

  return {
    v: 1,
    pcId: obj.pcId,
    pcName: obj.pcName,
    hosts: obj.hosts as string[],
    port: obj.port,
    pairToken: obj.pairToken.toLowerCase(),
    certFingerprint: obj.certFingerprint
  };
}

const WINDOWS_RESERVED_NAMES = new Set([
  'CON',
  'PRN',
  'AUX',
  'NUL',
  'COM1',
  'COM2',
  'COM3',
  'COM4',
  'COM5',
  'COM6',
  'COM7',
  'COM8',
  'COM9',
  'LPT1',
  'LPT2',
  'LPT3',
  'LPT4',
  'LPT5',
  'LPT6',
  'LPT7',
  'LPT8',
  'LPT9'
]);

/**
 * 受信ファイル名を Windows で安全なファイル名にサニタイズする。
 * パストラバーサルや禁止文字・予約デバイス名を無害化する。
 */
export function sanitizeFileName(rawName: string): string {
  const withoutSeparators = rawName.replaceAll('\\', '/');
  const base = path.posix.basename(withoutSeparators);
  // 制御文字・Windows 禁止文字をアンダースコアへ置換
  let cleaned = base.replace(/[\u0000-\u001f<>:"/\\|?*]/g, '_');
  // 末尾のドット・空白は Windows でトラブルになるため除去
  cleaned = cleaned.replace(/[. ]+$/g, '').trim();

  if (!cleaned || cleaned === '.' || cleaned === '..') {
    return 'file';
  }

  // 長すぎるファイル名を拡張子ごと保護して短縮
  const maxLength = 180;
  if (cleaned.length > maxLength) {
    const ext = path.posix.extname(cleaned);
    const stem = cleaned.slice(0, maxLength - Math.min(ext.length, 20));
    cleaned = `${stem}${ext.slice(0, 20)}`;
  }

  const ext = path.posix.extname(cleaned);
  const stem = ext ? cleaned.slice(0, -ext.length) : cleaned;
  if (WINDOWS_RESERVED_NAMES.has(stem.toUpperCase())) {
    cleaned = `_${cleaned}`;
  }

  return cleaned;
}
