import type {
  CameraScanMode,
  ClipboardOrigin,
  PhoneControlCommand,
  PhotoItem,
  ScreenQuality,
  SeamlessCursorEventCommand,
  SeamlessCursorSide,
  SeamlessCursorTriggerMode,
  TransferKind,
  TransportType
} from './protocol';

/** モバイル回線（5G＋Tailscale）時の同期モード */
export type MeteredSyncMode = 'thumbnail_only' | 'full_sync' | 'manual_only';

/** Phase 4 拡張: シームレスカーソルの動作方式（ユーザー補助を使わない UHID 一本化） */
export type SeamlessCursorBackend = 'scrcpy_uhid';

/** PC アプリの設定 */
export interface AppSettings {
  photosDir: string;
  downloadsDir: string;
  autoCopyReceivedImages: boolean;
  openAtLogin: boolean;
  edgeDropEnabled: boolean;
  edgeDropSide: 'right' | 'left';
  edgeDropVerticalPos: number;
  edgeDropHeight: number;
  manualTailscaleIp: string;
  adbSilentInstall: boolean;
  hotkeyEnabled: boolean;
  hotkey: string;
  meteredSyncMode: MeteredSyncMode;
  // Phase 2 設定項目
  clipboardSyncEnabled: boolean;
  notificationMirrorEnabled: boolean;
  privacyMode: boolean;
  autoCopyOtp: boolean;
  lowBatteryNotifyEnabled: boolean;
  allowRemotePowerControl: boolean;
  // Phase 3 設定項目
  scrcpyPath: string;
  scrcpyAudioEnabled: boolean;
  // Phase 4 設定項目
  seamlessCursorEnabled: boolean;
  seamlessCursorTriggerMode: SeamlessCursorTriggerMode;
  seamlessCursorHotkey: string;
  seamlessCursorSide: SeamlessCursorSide;
  seamlessCursorBackend: SeamlessCursorBackend;
  wirelessAdbAddress: string;
}

/** 永続化するペアリング済み Android 端末情報（内部用・authToken 含む） */
export interface PairedDeviceInfo {
  deviceId: string;
  deviceName: string;
  androidPort: number;
  androidCertFingerprint: string;
  tailscaleIp: string | null;
  lastLanIp: string | null;
  authToken: string;
  pairedAt: number;
}

/** UI（Renderer）へ安全に公開するペアリング済み端末情報（秘密情報を除外） */
export interface PublicPairedDevice {
  deviceId: string;
  deviceName: string;
  androidPort: number;
  androidCertFingerprint: string;
  tailscaleIp: string | null;
  lastLanIp: string | null;
  pairedAt: number;
}

/** 接続状態スナップショット */
export interface ConnectionState {
  wsConnected: boolean;
  transport: TransportType | null;
  isMetered: boolean;
  androidReachable: boolean;
  activeHost: string | null;
  lastKnockAt: number | null;
  lastSeenAt: number | null;
  pcHosts: string[];
  pcTailscaleIp: string | null;
  tetheringGatewayIp: string | null;
}

/** 送受信履歴レコード */
export interface TransferRecord {
  id: string;
  direction: 'send' | 'receive';
  kind: TransferKind | 'url';
  name: string;
  size?: number;
  savedPath?: string;
  url?: string;
  status: 'success' | 'error';
  detail?: string;
  timestamp: number;
}

/** QR ペアリング表示用情報 */
export interface PairingDisplayInfo {
  uri: string;
  qrDataUrl: string;
  expiresAt: number;
  pcId: string;
  pcName: string;
  certFingerprint: string;
  hosts: string[];
}

/** 写真トレイ表示項目 */
export interface PhotoTrayItem extends PhotoItem {
  thumbDataUrl?: string;
}

/** Phase 2: スマホ電池・充電状態スナップショット */
export interface DeviceStatusSnapshot {
  batteryLevel: number;
  isCharging: boolean;
  updatedAt: number;
}

/** Phase 2: ミラーリング通知アイテム */
export interface MirroredNotificationItem {
  key: string;
  packageName: string;
  appName: string;
  title: string;
  text: string;
  otpCode: string | null;
  canReply: boolean;
  postedAt: number;
}

/** Phase 2: クリップボード履歴アイテム */
export interface ClipboardHistoryItem {
  id: string;
  kind: 'text' | 'image';
  origin: ClipboardOrigin;
  hash: string;
  text?: string;
  imageDataUrl?: string;
  byteLength: number;
  ts: number;
}

/** Phase 3: スマホ画面ミラーリング状態スナップショット */
export interface PhoneScreenStateSnapshot {
  active: boolean;
  width: number;
  height: number;
  reason: string | null;
}

/** Phase 3: scrcpy 高画質ミラーリング状態スナップショット */
export interface ScrcpyStatus {
  installed: boolean;
  executablePath: string | null;
  running: boolean;
  cursorRunning: boolean;
  adbAvailable: boolean;
  adbDevices: string[];
  guideMessage: string | null;
  lastError: string | null;
}

/** Phase 3: Renderer へ配信するスマホ画面フレーム */
export interface PhoneScreenFramePayload {
  width: number;
  height: number;
  data: Uint8Array;
}

/** Phase 4: シームレスカーソル状態スナップショット */
export interface SeamlessCursorStatus {
  enabled: boolean;
  standby: boolean;
  active: boolean;
  triggerMode: SeamlessCursorTriggerMode;
  side: SeamlessCursorSide;
  hotkey: string;
  backend: SeamlessCursorBackend;
  serial: string | null;
  lastError: string | null;
}

/** Phase 4: ネットワーク診断の個別チェック結果 */
export interface DiagnosticCheckItem {
  name: string;
  ok: boolean;
  detail: string;
}

/** Phase 4: ネットワーク接続診断の統合結果 */
export interface ConnectionDiagnosticsResult {
  testedAt: number;
  checks: DiagnosticCheckItem[];
  summary: string;
}

/** Phase 4: Xperia 書類スキャン最新受信結果 */
export interface ScanResultInfo {
  requestId: string;
  mode?: CameraScanMode;
  fileName: string;
  savedPath: string;
  receivedAt: number;
}

/** Renderer 側へ配信する統合状態スナップショット */
export interface LinkFlowStateSnapshot {
  pcId: string;
  pcName: string;
  certFingerprint: string;
  pairedDevice: PublicPairedDevice | null;
  connection: ConnectionState;
  settings: AppSettings;
  history: TransferRecord[];
  // Phase 2 状態
  deviceStatus: DeviceStatusSnapshot | null;
  notifications: MirroredNotificationItem[];
  clipboardHistory: ClipboardHistoryItem[];
  /** ADB（scrcpy-server）経由でスマホのコピーをすぐ受け取れている間 true */
  phoneClipboardLive: boolean;
  findPhoneActive: boolean;
  // Phase 3 状態
  phoneScreenState: PhoneScreenStateSnapshot;
  scrcpyStatus: ScrcpyStatus;
  // Phase 4 状態
  seamlessCursor: SeamlessCursorStatus;
  pendingScanRequestId: string | null;
  latestScanResult: ScanResultInfo | null;
}

/** Preload 経由で公開するブリッジ API 型 */
export interface LinkFlowBridgeApi {
  getState(): Promise<LinkFlowStateSnapshot>;
  onStateUpdated(cb: (snapshot: LinkFlowStateSnapshot) => void): () => void;
  onPhotoAdded(cb: (item: PhotoItem) => void): () => void;
  generatePairing(): Promise<PairingDisplayInfo>;
  unpairDevice(): Promise<LinkFlowStateSnapshot>;
  updateSettings(partial: Partial<AppSettings>): Promise<AppSettings>;
  pickFolder(kind: 'photos' | 'downloads'): Promise<string | null>;
  sendFiles(filePaths: string[]): Promise<TransferRecord[]>;
  sendUrl(url: string): Promise<TransferRecord>;
  fetchRecentPhotos(limit?: number): Promise<{ isMetered: boolean; items: PhotoTrayItem[] }>;
  fetchPhotoFullAndCopy(photo: PhotoItem): Promise<{ savedPath: string; copied: boolean }>;
  startPhotoDrag(photo: PhotoItem): Promise<void>;
  openSavedPath(targetPath: string): Promise<void>;
  triggerKnock(): Promise<ConnectionState>;
  edgeDropSetExpanded(expanded: boolean): Promise<void>;
  getDropFilePaths(files: File[]): string[];
  // Phase 2 IPC
  sendClipboardText(text: string): Promise<ClipboardHistoryItem>;
  replyNotification(key: string, text: string): Promise<boolean>;
  dismissNotification(key: string): Promise<void>;
  toggleFindPhone(action?: 'start' | 'stop'): Promise<boolean>;
  togglePrivacyMode(): Promise<AppSettings>;
  // Phase 3 IPC & イベント
  onPhoneScreenFrame(cb: (frame: PhoneScreenFramePayload) => void): () => void;
  startPhoneScreenMirror(quality?: ScreenQuality): Promise<{ active: boolean }>;
  stopPhoneScreenMirror(): Promise<{ active: boolean }>;
  sendPhoneControl(command: PhoneControlCommand): Promise<boolean>;
  launchScrcpy(): Promise<ScrcpyStatus>;
  stopScrcpy(): Promise<ScrcpyStatus>;
  getScrcpyStatus(): Promise<ScrcpyStatus>;
  adbPair(hostPort: string, pairingCode: string): Promise<{ ok: boolean; output: string }>;
  adbConnect(hostPort: string): Promise<ScrcpyStatus>;
  adbDisconnect(hostPort?: string): Promise<ScrcpyStatus>;
  adbEnableTcpip(targetIp?: string): Promise<{
    ok: boolean;
    address: string | null;
    status: ScrcpyStatus;
    detail: string;
  }>;
  launchScrcpyCursor(): Promise<ScrcpyStatus>;
  stopScrcpyCursor(): Promise<ScrcpyStatus>;
  // Phase 4 IPC
  toggleSeamlessCursor(): Promise<SeamlessCursorStatus>;
  exitSeamlessCursor(): Promise<SeamlessCursorStatus>;
  sendSeamlessCursorEvent(command: SeamlessCursorEventCommand): void;
  requestCameraScan(mode: CameraScanMode): Promise<{ ok: boolean; requestId: string; via: 'ws' | 'http' }>;
  runConnectionDiagnostics(): Promise<ConnectionDiagnosticsResult>;
}
