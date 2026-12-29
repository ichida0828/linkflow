import crypto from 'node:crypto';
import path from 'node:path';

/** LinkFlow 通信プロトコル定数（Phase 1 / v1 + Phase 2 拡張） */
export const PROTOCOL_VERSION = 1 as const;
export const PC_SERVER_PORT = 51820;
export const MDNS_SERVICE_TYPE = 'linkflow';
export const PAIR_TOKEN_TTL_MS = 5 * 60 * 1000; // 5分
export const WS_KEEPALIVE_INTERVAL_MS = 15 * 1000; // 15秒
export const CLIPBOARD_TEXT_MAX_BYTES = 256 * 1024; // 256KB
export const CLIPBOARD_IMAGE_MAX_BYTES = 8 * 1024 * 1024; // 8MB
export const CLIPBOARD_LOOP_COOLDOWN_MS = 3000; // 3秒

export type TransferKind = 'photo' | 'file' | 'apk';
export type TransportType = 'lan' | 'tethering' | 'relay' | 'p2p';
export type ClipboardOrigin = 'pc' | 'android';
export type FindPhoneAction = 'start' | 'stop';

/** QR ペアリング URI 内のペイロード */
export interface PairingQrPayload {
  v: 1;
  pcId: string;
  pcName: string;
  hosts: string[];
  port: number;
  pairToken: string;
  certFingerprint: string;
  relayUrl?: string;
  /** true のとき、PC が中継経由のペアリング待機をしている（スマホは直接つなげなければ中継へ） */
  relayPair?: boolean;
  /** PC が、中継でのペアリングの返事に署名できる（スマホは署名のない返事を受け付けない） */
  pairProof?: number;
}

/** POST /api/pair リクエストボディ */
export interface PairRequest {
  pairToken: string;
  deviceId: string;
  deviceName: string;
  androidPort: number;
  androidCertFingerprint: string;
  tailscaleIp?: string | null;
  /** 使い捨ての公開鍵（P-256・SPKI の base64）。あれば、返事は署名付きになる */
  pairKey?: string;
}

/** POST /api/pair レスポンスボディ */
export interface PairResponse {
  authToken: string;
  pcId: string;
  pcName: string;
  pcTailscaleIp?: string | null;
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
  tailscaleIp?: string | null;
}

/** POST /api/upload レスポンスボディ */
export interface UploadResponse {
  ok: boolean;
  transferId: string;
  savedPath: string;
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

/** WebSocket メッセージ定義（wss://<pc>:51820/ws またはリレー WS_JSON） */
export interface WsHelloMessage {
  type: 'hello';
  deviceId: string;
  deviceName: string;
  transport: TransportType;
  isMetered: boolean;
  androidPort: number;
  tailscaleIp?: string | null;
  /** スマートフォンの今の IPv4（Wi-Fi など）。中継・P2P でつながっている間だけ入る。同じ LAN に戻すために使う */
  lanIps?: string[];
}

export interface WsNetworkStatusMessage {
  type: 'network_status';
  transport: TransportType;
  isMetered: boolean;
  tailscaleIp?: string | null;
  /** スマートフォンの今の IPv4（Wi-Fi など）。中継・P2P でつながっている間だけ入る。同じ LAN に戻すために使う */
  lanIps?: string[];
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
  /** 何も通信がなければ、次の ping をこの時間後に送るという予告（スマートフォン → PC。省略可） */
  nextPingInMs?: number;
}

export interface WsPongMessage {
  type: 'pong';
  ts: number;
}

/** Phase 2: ユニバーサルクリップボード（WS メッセージ） */
export interface ClipboardSyncMessage {
  type: 'clipboard_sync';
  kind: 'text';
  text: string;
  hash: string;
  origin: ClipboardOrigin;
  ts: number;
}

/** Phase 2: POST /api/clipboard テキストリクエスト */
export interface ClipboardTextRequest {
  kind: 'text';
  text: string;
  hash: string;
  origin: ClipboardOrigin;
}

/** Phase 2: POST /api/clipboard レスポンス */
export interface ClipboardResponse {
  ok: boolean;
  hash: string;
}

/** Phase 2: 通知ミラーリング（WS: Android -> PC） */
export interface NotificationPostedMessage {
  type: 'notification_posted';
  key: string;
  packageName: string;
  appName: string;
  title: string;
  text: string;
  otpCode: string | null;
  canReply: boolean;
  postedAt: number;
}

/** Phase 2: 通知削除（WS: Android -> PC） */
export interface NotificationRemovedMessage {
  type: 'notification_removed';
  key: string;
}

/** Phase 2: 通知簡易返信（WS: PC -> Android） */
export interface NotificationReplyMessage {
  type: 'notification_reply';
  key: string;
  text: string;
}

/** Phase 2: POST /api/notifications/reply リクエスト */
export interface NotificationReplyRequest {
  key: string;
  text: string;
}

/** Phase 2: POST /api/notifications/reply レスポンス */
export interface NotificationReplyResponse {
  ok: boolean;
}

/** Phase 2: スマホ -> PC リモコン入力コマンド */
export type RemoteMouseButton = 'left' | 'right' | 'middle';
export type RemoteKeyName =
  | 'enter'
  | 'backspace'
  | 'tab'
  | 'escape'
  | 'up'
  | 'down'
  | 'left'
  | 'right'
  | 'space'
  | 'copy'
  | 'paste'
  | 'undo'
  | 'select_all'
  | 'alt_tab'
  | 'win_d';
export type RemoteMediaCommand =
  | 'play_pause'
  | 'next'
  | 'prev'
  | 'vol_up'
  | 'vol_down'
  | 'vol_mute';
export type RemotePowerCommand = 'lock' | 'sleep';

/** 発表モードのレーザーポインターを出す画面（external は外部ディスプレイ、なければプライマリ） */
export type LaserDisplayTarget = 'external' | 'primary';

export type RemoteInputCommand =
  | { type?: 'remote_input'; action: 'mouse_move'; dx: number; dy: number }
  | { type?: 'remote_input'; action: 'mouse_click'; button: RemoteMouseButton; doubleClick?: boolean }
  | { type?: 'remote_input'; action: 'mouse_button'; button: RemoteMouseButton; down: boolean }
  | { type?: 'remote_input'; action: 'mouse_scroll'; dx: number; dy: number }
  | { type?: 'remote_input'; action: 'text_input'; text: string }
  | { type?: 'remote_input'; action: 'key_press'; key: RemoteKeyName }
  | { type?: 'remote_input'; action: 'media'; command: RemoteMediaCommand }
  | { type?: 'remote_input'; action: 'power'; command: RemotePowerCommand }
  | { type?: 'remote_input'; action: 'mouse_abs_move'; xRatio: number; yRatio: number }
  | {
      type?: 'remote_input';
      action: 'mouse_abs_click';
      xRatio: number;
      yRatio: number;
      button: RemoteMouseButton;
      doubleClick?: boolean;
    }
  | {
      type?: 'remote_input';
      action: 'mouse_drag';
      startXRatio: number;
      startYRatio: number;
      endXRatio: number;
      endYRatio: number;
    }
  | { type?: 'remote_input'; action: 'laser_start'; display: LaserDisplayTarget }
  | { type?: 'remote_input'; action: 'laser_move'; dx: number; dy: number }
  | { type?: 'remote_input'; action: 'laser_stop' };

export type RemoteInputWsMessage = RemoteInputCommand & { type: 'remote_input' };

export interface RemoteInputErrorMessage {
  type: 'remote_input_error';
  message: string;
}

/** Phase 3: 双方向リモート画面操作 */
export type ScreenQuality = 'normal' | 'low';
export type PhoneScreenControlAction = 'start' | 'stop';
export type PhoneGlobalActionCommand =
  | 'back'
  | 'home'
  | 'recents'
  | 'notifications'
  | 'lock_screen';

export const SCREEN_FRAME_HEADER_BYTES = 8;

/** Phase 3: スマホ画面ミラーリング開始／停止制御（WS: PC -> Android） */
export interface PhoneScreenControlMessage {
  type: 'phone_screen_control';
  action: PhoneScreenControlAction;
  quality?: ScreenQuality;
}

/** Phase 3: POST /api/screen/phone/control リクエスト */
export interface PhoneScreenControlRequest {
  type?: 'phone_screen_control';
  action: PhoneScreenControlAction;
  quality?: ScreenQuality;
}

/** Phase 3: POST /api/screen/phone/control レスポンス */
export interface PhoneScreenControlResponse {
  ok: boolean;
  active: boolean;
}

/** Phase 3: スマホ画面ミラーリング状態通知（WS: Android -> PC） */
export interface PhoneScreenStateMessage {
  type: 'phone_screen_state';
  active: boolean;
  width: number;
  height: number;
  reason: string | null;
}

/** Phase 3: スマホ遠隔操作コマンド（WS / REST 共通: PC -> Android） */
export type PhoneControlCommand =
  | { type?: 'phone_control'; action: 'tap'; xRatio: number; yRatio: number }
  | {
      type?: 'phone_control';
      action: 'long_press';
      xRatio: number;
      yRatio: number;
      durationMs?: number;
    }
  | {
      type?: 'phone_control';
      action: 'swipe';
      startXRatio: number;
      startYRatio: number;
      endXRatio: number;
      endYRatio: number;
      durationMs?: number;
    }
  | { type?: 'phone_control'; action: 'global_action'; command: PhoneGlobalActionCommand }
  | { type?: 'phone_control'; action: 'text_input'; text: string };

export type PhoneControlWsMessage = PhoneControlCommand & { type: 'phone_control' };

/** Phase 3: POST /api/screen/phone/control-input レスポンス */
export interface PhoneControlResponse {
  ok: boolean;
}

/** Phase 3: PC 画面配信画質切替メッセージ（WS /ws/pc-screen: Android -> PC） */
export interface PcScreenQualityMessage {
  type: 'pc_screen_quality';
  quality: ScreenQuality;
}

/** Phase 2: Android ステータス（電池残量・充電状態） */
export interface DeviceStatusMessage {
  type: 'device_status';
  batteryLevel: number;
  isCharging: boolean;
  ts: number;
}

/** 発表モードの開始・終了（WS: Android -> PC）。発表中は PC に通知を出さない。開いている間は 1 分ごとに再送される */
export interface PresentationStateMessage {
  type: 'presentation_state';
  active: boolean;
}

/** Phase 2: スマホを鳴らして探す（WS: PC -> Android） */
export interface FindPhoneMessage {
  type: 'find_phone';
  action: FindPhoneAction;
}

/** Phase 2: POST /api/find-phone リクエスト */
export interface FindPhoneRequest {
  action: FindPhoneAction;
}

/** Phase 2: POST /api/find-phone レスポンス */
export interface FindPhoneResponse {
  ok: boolean;
  active: boolean;
}

/** Phase 4: シームレスカーソル配置・発動方式・キー定義 */
export type SeamlessCursorSide = 'right' | 'left';
export type SeamlessCursorTriggerMode = 'hotkey_only' | 'edge_dwell' | 'edge_instant';
export type SeamlessCursorKey = 'back' | 'home' | 'recents' | 'enter' | 'backspace';

/** Phase 4: シームレスカーソル状態通知（WS: PC -> Android） */
export interface SeamlessCursorStateMessage {
  type: 'seamless_cursor_state';
  active: boolean;
  side: SeamlessCursorSide;
}

/** Phase 4: シームレスカーソル操作イベント（WS: PC -> Android） */
export type SeamlessCursorEventCommand =
  | { type?: 'seamless_cursor_event'; action: 'move'; dx: number; dy: number }
  | { type?: 'seamless_cursor_event'; action: 'click'; button: 'left' | 'right' }
  | { type?: 'seamless_cursor_event'; action: 'scroll'; dy: number }
  | { type?: 'seamless_cursor_event'; action: 'text_input'; text: string }
  | { type?: 'seamless_cursor_event'; action: 'key'; key: SeamlessCursorKey };

export type SeamlessCursorEventMessage = SeamlessCursorEventCommand & {
  type: 'seamless_cursor_event';
};

/** Phase 4: スマートフォンカメラ書類スキャンモード */
export type CameraScanMode = 'photo' | 'document_bw' | 'document_pdf';

/** Phase 4: カメラ撮影リクエスト（WS: PC -> Android） */
export interface CameraScanRequestMessage {
  type: 'camera_scan_request';
  requestId: string;
  mode: CameraScanMode;
}

/** Phase 4: POST /api/camera/scan リクエスト */
export interface CameraScanRequest {
  type?: 'camera_scan_request';
  requestId: string;
  mode: CameraScanMode;
}

/** Phase 4: POST /api/camera/scan レスポンス */
export interface CameraScanResponse {
  ok: boolean;
  requestId: string;
}

export type WsMessage =
  | WsHelloMessage
  | WsNetworkStatusMessage
  | WsPhotoAddedMessage
  | WsOpenUrlMessage
  | WsPingMessage
  | WsPongMessage
  | ClipboardSyncMessage
  | NotificationPostedMessage
  | NotificationRemovedMessage
  | NotificationReplyMessage
  | RemoteInputWsMessage
  | RemoteInputErrorMessage
  | DeviceStatusMessage
  | PresentationStateMessage
  | FindPhoneMessage
  | PhoneScreenControlMessage
  | PhoneScreenStateMessage
  | PhoneControlWsMessage
  | PcScreenQualityMessage
  | SeamlessCursorStateMessage
  | SeamlessCursorEventMessage
  | CameraScanRequestMessage;

/**
 * Phase 3: バイナリ映像フレーム（BigEndian uint32 width + uint32 height + JPEG）をパックする。
 */
export function packScreenFrame(width: number, height: number, jpegBuffer: Buffer): Buffer {
  if (
    !Number.isInteger(width) ||
    width <= 0 ||
    width > 0xffffffff ||
    !Number.isInteger(height) ||
    height <= 0 ||
    height > 0xffffffff
  ) {
    throw new RangeError('映像フレームの width / height は 1 以上 2^32-1 以下の整数である必要があります。');
  }
  if (!Buffer.isBuffer(jpegBuffer) || jpegBuffer.length === 0) {
    throw new Error('映像フレームの JPEG バッファが空です。');
  }
  const header = Buffer.allocUnsafe(SCREEN_FRAME_HEADER_BYTES);
  header.writeUInt32BE(width, 0);
  header.writeUInt32BE(height, 4);
  return Buffer.concat([header, jpegBuffer]);
}

/**
 * Phase 3: バイナリ映像フレーム（8バイト BigEndian ヘッダ + JPEG）を展開する。
 * 不正またはサイズ不足のフレームは null を返す。
 */
export function unpackScreenFrame(
  frame: Buffer
): { width: number; height: number; jpegBuffer: Buffer } | null {
  if (!Buffer.isBuffer(frame) || frame.length <= SCREEN_FRAME_HEADER_BYTES) {
    return null;
  }
  const width = frame.readUInt32BE(0);
  const height = frame.readUInt32BE(4);
  if (width === 0 || height === 0) {
    return null;
  }
  const jpegBuffer = frame.subarray(SCREEN_FRAME_HEADER_BYTES);
  if (jpegBuffer.length === 0) {
    return null;
  }
  return { width, height, jpegBuffer };
}

/**
 * テキスト（UTF-8）の SHA-256 を小文字64桁 hex で返す。
 */
export function hashClipboardText(text: string): string {
  return crypto.createHash('sha256').update(Buffer.from(text, 'utf8')).digest('hex').toLowerCase();
}

/**
 * バイナリバッファの SHA-256 を小文字64桁 hex で返す。
 */
export function hashClipboardBuffer(buf: Buffer): string {
  return crypto.createHash('sha256').update(buf).digest('hex').toLowerCase();
}

const VALID_MOUSE_BUTTONS = new Set<string>(['left', 'right', 'middle']);
const VALID_REMOTE_KEYS = new Set<string>([
  'enter',
  'backspace',
  'tab',
  'escape',
  'up',
  'down',
  'left',
  'right',
  'space',
  'copy',
  'paste',
  'undo',
  'select_all',
  'alt_tab',
  'win_d'
]);
const VALID_MEDIA_COMMANDS = new Set<string>([
  'play_pause',
  'next',
  'prev',
  'vol_up',
  'vol_down',
  'vol_mute'
]);
const VALID_POWER_COMMANDS = new Set<string>(['lock', 'sleep']);
const VALID_PHONE_GLOBAL_ACTIONS = new Set<string>([
  'back',
  'home',
  'recents',
  'notifications',
  'lock_screen'
]);
const VALID_SEAMLESS_KEYS = new Set<string>(['back', 'home', 'recents', 'enter', 'backspace']);
const VALID_CAMERA_SCAN_MODES = new Set<string>(['photo', 'document_bw', 'document_pdf']);

function isNormalizedRatio(value: unknown): value is number {
  return typeof value === 'number' && Number.isFinite(value) && value >= 0 && value <= 1;
}

/** レーザーの移動量（画面サイズに対する割合）。有限数で -1〜1 のみ有効 */
function isLaserDelta(value: unknown): value is number {
  return typeof value === 'number' && Number.isFinite(value) && value >= -1 && value <= 1;
}

/**
 * Phase 2 / Phase 3 リモコン入力ペイロード（WS / REST 共通）が仕様準拠か検証する。
 */
export function isValidRemoteInput(payload: unknown): payload is RemoteInputCommand {
  if (!payload || typeof payload !== 'object' || Array.isArray(payload)) {
    return false;
  }
  const obj = payload as Record<string, unknown>;
  if (obj.type !== undefined && obj.type !== 'remote_input') {
    return false;
  }
  if (typeof obj.action !== 'string') {
    return false;
  }

  switch (obj.action) {
    case 'mouse_move':
    case 'mouse_scroll':
      return (
        typeof obj.dx === 'number' &&
        Number.isFinite(obj.dx) &&
        typeof obj.dy === 'number' &&
        Number.isFinite(obj.dy)
      );
    case 'mouse_click':
      return (
        typeof obj.button === 'string' &&
        VALID_MOUSE_BUTTONS.has(obj.button) &&
        (obj.doubleClick === undefined || typeof obj.doubleClick === 'boolean')
      );
    case 'mouse_button':
      return (
        typeof obj.button === 'string' &&
        VALID_MOUSE_BUTTONS.has(obj.button) &&
        typeof obj.down === 'boolean'
      );
    case 'mouse_abs_move':
      return isNormalizedRatio(obj.xRatio) && isNormalizedRatio(obj.yRatio);
    case 'mouse_abs_click':
      return (
        isNormalizedRatio(obj.xRatio) &&
        isNormalizedRatio(obj.yRatio) &&
        typeof obj.button === 'string' &&
        VALID_MOUSE_BUTTONS.has(obj.button) &&
        (obj.doubleClick === undefined || typeof obj.doubleClick === 'boolean')
      );
    case 'mouse_drag':
      return (
        isNormalizedRatio(obj.startXRatio) &&
        isNormalizedRatio(obj.startYRatio) &&
        isNormalizedRatio(obj.endXRatio) &&
        isNormalizedRatio(obj.endYRatio)
      );
    case 'laser_start':
      return obj.display === 'external' || obj.display === 'primary';
    case 'laser_move':
      return isLaserDelta(obj.dx) && isLaserDelta(obj.dy);
    case 'laser_stop':
      return true;
    case 'text_input':
      return typeof obj.text === 'string' && obj.text.length <= 16384;
    case 'key_press':
      return typeof obj.key === 'string' && VALID_REMOTE_KEYS.has(obj.key);
    case 'media':
      return typeof obj.command === 'string' && VALID_MEDIA_COMMANDS.has(obj.command);
    case 'power':
      return typeof obj.command === 'string' && VALID_POWER_COMMANDS.has(obj.command);
    default:
      return false;
  }
}

/**
 * Phase 3 スマホ遠隔操作ペイロード（WS / REST 共通）が仕様準拠か検証する。
 */
export function isValidPhoneControl(payload: unknown): payload is PhoneControlCommand {
  if (!payload || typeof payload !== 'object' || Array.isArray(payload)) {
    return false;
  }
  const obj = payload as Record<string, unknown>;
  if (obj.type !== undefined && obj.type !== 'phone_control') {
    return false;
  }
  if (typeof obj.action !== 'string') {
    return false;
  }

  switch (obj.action) {
    case 'tap':
      return isNormalizedRatio(obj.xRatio) && isNormalizedRatio(obj.yRatio);
    case 'long_press':
      return (
        isNormalizedRatio(obj.xRatio) &&
        isNormalizedRatio(obj.yRatio) &&
        (obj.durationMs === undefined ||
          (typeof obj.durationMs === 'number' &&
            Number.isFinite(obj.durationMs) &&
            obj.durationMs > 0 &&
            obj.durationMs <= 10000))
      );
    case 'swipe':
      return (
        isNormalizedRatio(obj.startXRatio) &&
        isNormalizedRatio(obj.startYRatio) &&
        isNormalizedRatio(obj.endXRatio) &&
        isNormalizedRatio(obj.endYRatio) &&
        (obj.durationMs === undefined ||
          (typeof obj.durationMs === 'number' &&
            Number.isFinite(obj.durationMs) &&
            obj.durationMs > 0 &&
            obj.durationMs <= 10000))
      );
    case 'global_action':
      return typeof obj.command === 'string' && VALID_PHONE_GLOBAL_ACTIONS.has(obj.command);
    case 'text_input':
      return typeof obj.text === 'string' && obj.text.length <= 16384;
    default:
      return false;
  }
}

/**
 * Phase 4: カメラ撮影スキャンモードが仕様準拠か検証する。
 */
export function isValidCameraScanMode(value: unknown): value is CameraScanMode {
  return typeof value === 'string' && VALID_CAMERA_SCAN_MODES.has(value);
}

/**
 * Phase 4: シームレスカーソル操作イベントペイロードが仕様準拠か検証する。
 */
export function isValidSeamlessCursorEvent(payload: unknown): payload is SeamlessCursorEventCommand {
  if (!payload || typeof payload !== 'object' || Array.isArray(payload)) {
    return false;
  }
  const obj = payload as Record<string, unknown>;
  if (obj.type !== undefined && obj.type !== 'seamless_cursor_event') {
    return false;
  }
  if (typeof obj.action !== 'string') {
    return false;
  }

  switch (obj.action) {
    case 'move':
      return (
        typeof obj.dx === 'number' &&
        Number.isFinite(obj.dx) &&
        typeof obj.dy === 'number' &&
        Number.isFinite(obj.dy)
      );
    case 'click':
      return obj.button === 'left' || obj.button === 'right';
    case 'scroll':
      return typeof obj.dy === 'number' && Number.isFinite(obj.dy);
    case 'text_input':
      return typeof obj.text === 'string' && obj.text.length <= 16384;
    case 'key':
      return typeof obj.key === 'string' && VALID_SEAMLESS_KEYS.has(obj.key);
    default:
      return false;
  }
}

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

  let relayUrl: string | undefined;
  if (obj.relayUrl !== undefined) {
    if (typeof obj.relayUrl !== 'string') {
      throw new Error('ペアリングペイロードの relayUrl が不正です。');
    }
    const trimmedRelay = obj.relayUrl.trim();
    if (trimmedRelay.length > 0) {
      if (!isValidHttpUrl(trimmedRelay)) {
        throw new Error('ペアリングペイロードの relayUrl が不正です。');
      }
      relayUrl = trimmedRelay;
    }
  }

  return {
    v: 1,
    pcId: obj.pcId,
    pcName: obj.pcName,
    hosts: obj.hosts as string[],
    port: obj.port,
    pairToken: obj.pairToken.toLowerCase(),
    certFingerprint: obj.certFingerprint,
    ...(relayUrl ? { relayUrl } : {}),
    ...(relayUrl && obj.relayPair === true ? { relayPair: true } : {}),
    ...(typeof obj.pairProof === 'number' ? { pairProof: obj.pairProof } : {})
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
