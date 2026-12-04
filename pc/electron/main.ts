import crypto from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import {
  app,
  BrowserWindow,
  clipboard,
  dialog,
  globalShortcut,
  ipcMain,
  Menu,
  nativeImage,
  nativeTheme,
  Notification,
  shell,
  Tray
} from 'electron';
import QRCode from 'qrcode';
import { sendApk } from './apkInstaller';
import { AndroidHttpsClient, RELAY_VIRTUAL_HOST } from './client';
import { ClipboardSyncManager } from './clipboardSync';
import { PhoneClipboardWatcher } from './phoneClipboardWatcher';
import { DiscoveryManager, runConnectionDiagnostics } from './discovery';
import { EdgeDropWindowManager } from './edgeDropWindow';
import {
  formatTrayTooltip,
  LowBatteryMonitor,
  NotificationMirrorManager
} from './phase2Features';
import {
  encodePairingUri,
  isValidCameraScanMode,
  isValidHttpUrl,
  PC_SERVER_PORT,
  PROTOCOL_VERSION,
  sanitizeFileName,
  type CameraScanMode,
  type FindPhoneAction,
  type PairingQrPayload,
  type PhotoItem,
  type TransferKind,
  type TransportType
} from './protocol';
import { PcScreenStreamer } from './pcScreenStreamer';
import { LruCache, mapWithConcurrency } from './photoThumbCache';
import { RelayTunnelClient, type RelayConnectionState } from './relayTunnel';
import { RemoteControlManager } from './remoteControl';
import { ScrcpyManager } from './scrcpyManager';
import { resolveSeamlessHotkeyAction, SeamlessUhidCursorService } from './seamlessCursor';
import { SecurityManager, toPublicPairedDevice } from './security';
import { LinkFlowServer } from './server';
import { formatTimestampPrefix, TransferManager } from './transfer';
import type {
  AppSettings,
  ConnectionState,
  LinkFlowStateSnapshot,
  PairingDisplayInfo,
  PhoneScreenStateSnapshot,
  PhotoTrayItem,
  ScanResultInfo,
  ScrcpyStatus,
  SeamlessCursorStatus,
  TransferRecord
} from './types';

// 32x32 のシンプルな PNG トレイ／ウィンドウアイコン（Windows の nativeImage は SVG 非対応のため PNG を使用）
const TRAY_ICON_PNG =
  'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAACAAAAAgCAYAAABzenr0AAAAAXNSR0IArs4c6QAAAARnQU1BAACxjwv8YQUAAAAJcEhZcwAADsMAAA7DAcdvqGQAAAKRSURBVFhH1Zc9bBMxFMczMnZkCxJ3sDIipm5siJEBKa3dAbaKpUhIKAsLIFWCobCwMJQBhFhgBCSkslWCgS5VBpCSO6cNaSkH+Tijd7Gvznu+8zmEgb/0U5T4nd/z8/Nzrlb7XxWsdM6f5mLRBNvMVfVGdDJgnWshE29CLmQhTGwFy9HNs432KTzHTKo3egshF82Qi4Q4c9LdgMDxnJUFaQ153KMTe5GELL6C53YqZNHSbKsupIl9FEo5xxPMg3Xsi2iSdr+VX7ixJx+8OpKXmj0yhoFCxj5zQcHMsuePXv+UoF+DVPL1PhlHJOFKdA77zgQpsjzgBJxqVQki4N2X2LdavV/qTdaeHHoFQbIAzQMbwd6++JDIjzuDSuy2R3kQaSrlvec/qOOc7sZUANDBsBE4/xsNRqnFcU47d666HTaQV+9+J6ss41NrKEfj4wC2d4dkzin0NsDFQgY9gSPYP0pz53AssQ1Bd8gzrHOZDJawuLafObh4az/7Dp/ezuE0LMerkwzALWcxsGGu9P3n39lvug/4OFdM2jOkwjJIwGm+82xS5bpW7pdWPQVOXhaAar/EwAQ791ypHRYtqVOQNSFqoLj+sC/HRnV/647JCSgCjrKuFQwUvzqItVrARQsbaPYODO8zSNcKIqk3WifyAMrugc13xw1pnEq583VIVlrG6uMDMie5D6ApYCMT717vAI7+VAAgiAobmuAgoPqxTRUCJrax70yuLABmEAV768S6ei3brYiBPYW9vf30kIy5QbegTQEXm/TBOcDE1lTlFwmM5h5E5ry3gH2VSr2Q0Mm8gReUCiu3KWvTLH5LJ3UT8PhLacH5CCZS2+L+3wjvj7rP/wtBVtRpgS3Kgd99U/0HjCDEVbuAjdAAAAAASUVORK5CYII=';

const PHOTO_EXT_REGEX = /\.(png|jpe?g|webp|gif|bmp|heic|heif)$/i;

function guessMimeType(fileName: string): string {
  const ext = path.extname(fileName).toLowerCase();
  switch (ext) {
    case '.png':
      return 'image/png';
    case '.jpg':
    case '.jpeg':
      return 'image/jpeg';
    case '.webp':
      return 'image/webp';
    case '.gif':
      return 'image/gif';
    case '.bmp':
      return 'image/bmp';
    case '.apk':
      return 'application/vnd.android.package-archive';
    case '.pdf':
      return 'application/pdf';
    case '.txt':
      return 'text/plain';
    case '.zip':
      return 'application/zip';
    default:
      return 'application/octet-stream';
  }
}

function guessTransferKind(fileName: string): TransferKind {
  const lower = fileName.toLowerCase();
  if (lower.endsWith('.apk')) return 'apk';
  if (PHOTO_EXT_REGEX.test(lower)) return 'photo';
  return 'file';
}

function notifySimple(title: string, body: string): void {
  try {
    if (Notification.isSupported()) {
      new Notification({ title, body }).show();
    }
  } catch {
    // 通知不可環境は無視
  }
}

/** サムネイル取得の同時接続数 */
const PHOTO_THUMB_CONCURRENCY = 4;
/** サムネイル data URL キャッシュの最大件数 */
const PHOTO_THUMB_CACHE_MAX = 200;

class LinkFlowAppController {
  private mainWindow: BrowserWindow | null = null;
  private tray: Tray | null = null;
  private broadcastStateScheduled = false;
  /** 写真サムネイルの data URL キャッシュ（キー: 写真 id:size） */
  private readonly thumbCache = new LruCache<string>(PHOTO_THUMB_CACHE_MAX);
  /** 進行中の原本写真ダウンロード（同一写真の二重ダウンロード・重複保存を防止） */
  private readonly inFlightPhotoDownloads = new Map<string, Promise<{ savedPath: string; copied: boolean }>>();

  private security!: SecurityManager;
  private transfer!: TransferManager;
  private server!: LinkFlowServer;
  private discovery!: DiscoveryManager;
  private edgeDrop!: EdgeDropWindowManager;
  private clipboardSync!: ClipboardSyncManager;
  private remoteControl!: RemoteControlManager;
  private lowBattery!: LowBatteryMonitor;
  private notificationMirror!: NotificationMirrorManager;
  private pcScreenStreamer!: PcScreenStreamer;
  private scrcpyManager!: ScrcpyManager;
  private phoneClipboardWatcher!: PhoneClipboardWatcher;
  private seamlessCursor!: SeamlessUhidCursorService;
  private client: AndroidHttpsClient | null = null;
  private relayTunnel: RelayTunnelClient | null = null;
  private relayTunnelConfigKey: string | null = null;
  private relayState: RelayConnectionState = 'idle';
  private relayError: string | null = null;
  private relayScreenSubscribed = false;
  private lastRelayScreenFrameAt = 0;

  private wsConnected = false;
  private transport: TransportType | null = null;
  private isMetered = false;
  private lastSeenAt: number | null = null;
  private history: TransferRecord[] = [];
  private findPhoneActive = false;
  private phoneScreenState: PhoneScreenStateSnapshot = {
    active: false,
    width: 0,
    height: 0,
    reason: null
  };
  private pendingScanRequestId: string | null = null;
  private pendingScanMode: CameraScanMode | undefined = undefined;
  private latestScanResult: ScanResultInfo | null = null;
  private rebuildTrayMenu: (() => void) | null = null;
  private seamlessStandbyPromise: Promise<ScrcpyStatus> | null = null;
  private photoCacheDir = '';
  private stateDirtyWhileHidden = false;
  private lastDeviceStatusKey: string | null = null;
  private lastWsNetworkKey: string | null = null;

  private readonly devServerUrl = process.env.VITE_DEV_SERVER_URL;
  private readonly distHtmlPath = path.resolve(__dirname, '..', 'dist', 'index.html');
  private readonly preloadPath = path.resolve(__dirname, 'preload.js');

  async init(): Promise<void> {
    const userDataDir = app.getPath('userData');
    this.photoCacheDir = path.join(userDataDir, 'photo-cache');
    fs.mkdirSync(this.photoCacheDir, { recursive: true });

    this.security = new SecurityManager({
      storageDir: path.join(userDataDir, 'linkflow-store'),
      defaultSettings: {
        photosDir: path.join(app.getPath('pictures'), 'LinkFlow'),
        downloadsDir: path.join(app.getPath('downloads'), 'LinkFlow')
      }
    });

    this.transfer = new TransferManager(() => this.security.getSettings());
    this.syncClientFromPaired();

    this.lowBattery = new LowBatteryMonitor({
      getSettings: () => this.security.getSettings(),
      notify: (title, body) => notifySimple(title, body)
    });

    this.clipboardSync = new ClipboardSyncManager({
      getSettings: () => this.security.getSettings(),
      isMetered: () => this.isMetered,
      sendTextToAndroid: async (text, hash) => {
        if (this.server.sendWsClipboardText(text, hash)) {
          return true;
        }
        const paired = this.security.getPairedDevice();
        const targetHost = this.resolveTargetHostOrRelay();
        if (paired && this.client && targetHost) {
          try {
            await this.client.pushClipboardText(targetHost, paired.androidPort, text, hash);
            return true;
          } catch {
            return false;
          }
        }
        return false;
      },
      sendImageToAndroid: async (pngBuffer, hash) => {
        const paired = this.security.getPairedDevice();
        const targetHost = this.resolveTargetHostOrRelay();
        if (paired && this.client && targetHost) {
          try {
            await this.client.pushClipboardImage(targetHost, paired.androidPort, pngBuffer, hash);
            return true;
          } catch {
            return false;
          }
        }
        return false;
      },
      onHistoryUpdated: () => {
        this.broadcastState();
      }
    });

    this.notificationMirror = new NotificationMirrorManager({
      getSettings: () => this.security.getSettings(),
      copyOtp: (otpCode) => {
        this.clipboardSync.applyLocalSilentText(otpCode);
      },
      notify: (title, body) => notifySimple(title, body)
    });

    this.remoteControl = new RemoteControlManager({
      getSettings: () => this.security.getSettings()
    });

    this.pcScreenStreamer = new PcScreenStreamer();
    this.scrcpyManager = new ScrcpyManager({
      getSettings: () => this.security.getSettings(),
      onStatusChanged: () => {
        this.broadcastState();
      }
    });

    // ADB でつながっている間だけ、スマホでコピーした文字をすぐ PC に入れる
    // scrcpy が未導入の間はキャッシュ判定だけで即 return し、adb.exe 起動を抑える
    this.phoneClipboardWatcher = new PhoneClipboardWatcher({
      isEnabled: () => this.security.getSettings().clipboardSyncEnabled,
      resolveTarget: async () => {
        const executablePath = await this.scrcpyManager.resolveExecutablePath();
        if (!executablePath) return null;
        const status = await this.scrcpyManager.getStatus();
        const serial = this.scrcpyManager.getPreferredAdbSerial(status);
        if (!serial) return null;
        const scrcpyServerPath = this.scrcpyManager.resolveScrcpyServerPath(executablePath);
        if (!scrcpyServerPath) return null;
        return {
          serial,
          adbCommand: this.scrcpyManager.resolveAdbCommand(executablePath),
          scrcpyServerPath
        };
      },
      onText: (text) => {
        const res = this.clipboardSync.applyPhoneClipboardText(text);
        if (res.applied) {
          this.broadcastState();
        }
      },
      onActiveChanged: () => {
        this.broadcastState();
      }
    });

    this.seamlessCursor = new SeamlessUhidCursorService({
      getSettings: () => this.security.getSettings(),
      preloadPath: this.preloadPath,
      devServerUrl: this.devServerUrl,
      distHtmlPath: this.distHtmlPath,
      onStatusChanged: () => {
        this.rebuildTrayMenu?.();
        this.broadcastState();
      }
    });

    this.discovery = new DiscoveryManager(
      this.security,
      () => this.client,
      {
        onStatusChanged: () => {
          this.broadcastState();
        }
      },
      // スマホと WS 接続中はノック間隔を 60 秒に延ばす
      { isWsConnected: () => this.wsConnected }
    );

    this.server = new LinkFlowServer({
      port: PC_SERVER_PORT,
      security: this.security,
      transfer: this.transfer,
      pcScreenStreamer: this.pcScreenStreamer,
      callbacks: {
        onPaired: () => {
          this.syncClientFromPaired();
          this.syncRelayConnection();
          void this.discovery.knockOnce(this.server.listeningPort);
          this.broadcastState();
          notifySimple('LinkFlow', 'Android 端末とペアリングしました');
        },
        onFileReceived: ({ transferId, fileName, kind, size, scanRequestId, result }) => {
          if (result.copiedToClipboard) {
            this.clipboardSync.syncCurrentImageBaseline();
          }
          this.pushHistory({
            id: transferId,
            direction: 'receive',
            kind,
            name: fileName,
            size,
            savedPath: result.savedPath,
            status: 'success',
            detail: result.copiedToClipboard ? '保存・クリップボードへコピー済み' : '保存済み',
            timestamp: Date.now()
          });
          if (scanRequestId) {
            const matchedPending = this.pendingScanRequestId === scanRequestId;
            this.latestScanResult = {
              requestId: scanRequestId,
              mode: matchedPending ? this.pendingScanMode : undefined,
              fileName,
              savedPath: result.savedPath,
              receivedAt: Date.now()
            };
            if (matchedPending) {
              this.pendingScanRequestId = null;
              this.pendingScanMode = undefined;
            }
            notifySimple('LinkFlow スキャン受信', `${fileName} を保存しました`);
            this.broadcastState();
          }
        },
        onOpenUrl: (url) => {
          void shell.openExternal(url);
          this.pushHistory({
            id: crypto.randomUUID(),
            direction: 'receive',
            kind: 'url',
            name: url,
            url,
            status: 'success',
            detail: 'ブラウザで開きました',
            timestamp: Date.now()
          });
        },
        onWsConnected: () => {
          this.wsConnected = true;
          this.lastSeenAt = Date.now();
          // 直結 WS が張られたら即座にリレーを切断して無料枠を節約する
          this.setRelayScreenSubscribed(false);
          this.syncRelayConnection();
          this.broadcastState();
        },
        onWsDisconnected: () => {
          this.wsConnected = false;
          this.transport = null;
          this.lastWsNetworkKey = null;
          this.phoneScreenState = {
            ...this.phoneScreenState,
            active: false
          };
          this.syncRelayConnection();
          this.broadcastState();
          // 切断後の復旧を早めるため、即ノックして間隔を 15 秒に戻す
          this.discovery.kick();
        },
        onWsHello: (msg) => {
          if (this.server.hasActiveWsClient) {
            this.wsConnected = true;
          }
          this.transport = msg.transport;
          this.isMetered = msg.isMetered;
          this.lastWsNetworkKey = `${msg.transport}|${msg.isMetered ? 1 : 0}`;
          this.lastSeenAt = Date.now();
          this.broadcastState();
        },
        onWsNetworkStatus: (msg) => {
          const nextKey = `${msg.transport}|${msg.isMetered ? 1 : 0}`;
          const changed = this.lastWsNetworkKey !== nextKey;
          this.lastWsNetworkKey = nextKey;
          this.transport = msg.transport;
          this.isMetered = msg.isMetered;
          this.lastSeenAt = Date.now();
          if (changed) {
            this.broadcastState();
          }
        },
        onWsPhotoAdded: (item) => {
          this.lastSeenAt = Date.now();
          this.broadcastPhotoAdded(item);
        },
        onClipboardText: ({ text, hash, origin }) => {
          this.lastSeenAt = Date.now();
          const res = this.clipboardSync.applyRemoteText(text, hash, origin);
          if (res.applied) {
            this.broadcastState();
          }
        },
        onClipboardImage: ({ pngBuffer, hash, origin }) => {
          this.lastSeenAt = Date.now();
          const res = this.clipboardSync.applyRemoteImage(pngBuffer, hash, origin);
          if (res.applied) {
            this.broadcastState();
          }
        },
        onNotificationPosted: (msg) => {
          this.lastSeenAt = Date.now();
          this.notificationMirror.handlePosted(msg);
          this.broadcastState();
        },
        onNotificationRemoved: (msg) => {
          this.lastSeenAt = Date.now();
          if (this.notificationMirror.handleRemoved(msg)) {
            this.broadcastState();
          }
        },
        onDeviceStatus: (msg) => {
          this.lastSeenAt = Date.now();
          const deviceKey = `${Math.round(msg.batteryLevel)}|${msg.isCharging ? 1 : 0}`;
          const changed = this.lastDeviceStatusKey !== deviceKey;
          this.lastDeviceStatusKey = deviceKey;
          this.lowBattery.update(msg);
          if (changed) {
            this.updateTrayTooltip();
            this.broadcastState();
          }
        },
        onRemoteInput: async (cmd) => {
          this.lastSeenAt = Date.now();
          await this.remoteControl.execute(cmd);
        },
        onPhoneScreenState: (msg) => {
          this.lastSeenAt = Date.now();
          this.phoneScreenState = {
            active: msg.active,
            width: msg.width,
            height: msg.height,
            reason: msg.reason
          };
          this.broadcastState();
        },
        onPcScreenFrame: (packedFrame) => {
          if (
            !this.relayScreenSubscribed ||
            this.server.hasActiveWsClient ||
            !this.relayTunnel?.isConnected()
          ) {
            return;
          }
          // リレー時は最大 4fps（250ms スロットル）に制限して無料枠を節約する
          const now = Date.now();
          if (now - this.lastRelayScreenFrameAt < 250) {
            return;
          }
          this.lastRelayScreenFrameAt = now;
          this.relayTunnel.sendPcScreenFrame(packedFrame);
        }
      }
    });

    this.server.setRelaySender((rawText) => this.relayTunnel?.sendWsJson(rawText) ?? false);
    await this.server.start();
    this.syncRelayConnection();

    const settings = this.security.getSettings();
    this.applyOpenAtLogin(settings.openAtLogin);
    this.syncGlobalHotkeys(settings);

    this.edgeDrop = new EdgeDropWindowManager({
      preloadPath: this.preloadPath,
      devServerUrl: this.devServerUrl,
      distHtmlPath: this.distHtmlPath,
      side: settings.edgeDropSide,
      enabled: settings.edgeDropEnabled,
      verticalPos: settings.edgeDropVerticalPos,
      barHeight: settings.edgeDropHeight
    });

    // ウィンドウ・トレイ・IPC を先に立ち上げて起動体感を最速化する
    this.registerIpcHandlers();
    this.createMainWindow();
    this.createTray();
    this.edgeDrop.create();

    this.clipboardSync.start();
    void this.discovery.start(this.server.listeningPort);
    this.phoneClipboardWatcher.start();

    void this.scrcpyManager.refreshStatus().then((scrcpyStatus) => {
      if (settings.seamlessCursorEnabled && scrcpyStatus.adbDevices.length > 0 && !scrcpyStatus.running) {
        void this.tryAutoStartSeamlessStandby();
      }
      this.broadcastState();
    });
  }

  shutdown(): void {
    globalShortcut.unregisterAll();
    this.setRelayScreenSubscribed(false);
    this.relayTunnel?.stop('idle');
    this.relayTunnel = null;
    this.relayTunnelConfigKey = null;
    this.seamlessCursor?.destroy();
    this.clipboardSync?.stop();
    void this.phoneClipboardWatcher?.stop();
    this.pcScreenStreamer?.stop();
    this.scrcpyManager?.shutdown();
    void this.remoteControl?.shutdown();
    this.discovery?.stop();
    this.client?.destroy();
    void this.server?.stop();
    this.edgeDrop?.destroy();
    this.tray?.destroy();
  }

  showMainWindow(): void {
    if (!this.mainWindow || this.mainWindow.isDestroyed()) {
      this.createMainWindow();
    }
    if (!this.mainWindow) return;
    if (this.mainWindow.isMinimized()) {
      this.mainWindow.restore();
    }
    this.mainWindow.show();
    this.mainWindow.moveTop();
    this.mainWindow.focus();
    this.flushPendingStateToMainWindow();
  }

  private syncClientFromPaired(): void {
    const paired = this.security.getPairedDevice();
    if (!paired) {
      this.client?.setRelayRequester(null);
      this.client = null;
      return;
    }
    if (this.client) {
      this.client.updateCredentials(paired.androidCertFingerprint, paired.authToken);
    } else {
      this.client = new AndroidHttpsClient({
        expectedCertFingerprint: paired.androidCertFingerprint,
        authToken: paired.authToken
      });
    }
    this.client.setRelayRequester((params) => {
      if (!this.relayTunnel || !this.relayTunnel.isConnected()) {
        return Promise.reject(new Error('クラウド中継経由でスマートフォンに接続されていません。'));
      }
      return this.relayTunnel.sendHttpRequest(params);
    });
  }

  /**
   * 直結ターゲット（LAN / テザリング）が利用不可かつリレー相手在室中であれば
   * 仮想ホスト RELAY_VIRTUAL_HOST を返す。
   */
  private resolveTargetHostOrRelay(): string | null {
    const net = this.discovery.getNetworkSnapshot();
    if (net.activeHost) {
      return net.activeHost;
    }
    if (!this.server.hasActiveWsClient && this.relayTunnel?.isConnected()) {
      return RELAY_VIRTUAL_HOST;
    }
    return this.discovery.resolveBestTargetHost();
  }

  private setRelayScreenSubscribed(active: boolean): void {
    if (this.relayScreenSubscribed === active) return;
    this.relayScreenSubscribed = active;
    this.lastRelayScreenFrameAt = 0;
    if (active) {
      // リレー時は常に low 画質固定
      this.pcScreenStreamer.setQuality('low');
    }
    this.server?.setExternalPcScreenSubscriber(active);
  }

  /**
   * 無料枠節約ルールに従ってリレー接続を管理する:
   * - 直結 WS 接続中、未ペアリング、relayEnabled=false、relayUrl 未設定時は即切断
   * - 未接続＆ペア済み＆relayEnabled＆relayUrl 非空時のみ接続
   */
  private syncRelayConnection(): void {
    const paired = this.security.getPairedDevice();
    const settings = this.security.getSettings();
    const relayUrl = settings.relayUrl.trim();
    const directWsActive = this.server?.hasActiveWsClient ?? false;

    if (!settings.relayEnabled) {
      this.setRelayScreenSubscribed(false);
      this.relayTunnel?.stop('disabled');
      this.relayTunnel = null;
      this.relayTunnelConfigKey = null;
      this.relayState = 'disabled';
      this.relayError = null;
      return;
    }

    if (!paired || !relayUrl || !isValidHttpUrl(relayUrl) || directWsActive) {
      this.setRelayScreenSubscribed(false);
      this.relayTunnel?.stop('idle');
      this.relayTunnel = null;
      this.relayTunnelConfigKey = null;
      this.relayState = 'idle';
      this.relayError =
        relayUrl && !isValidHttpUrl(relayUrl) ? '中継サーバー URL の形式が不正です。' : null;
      return;
    }

    const configKey = `${relayUrl}|${paired.authToken}`;
    if (this.relayTunnel && this.relayTunnelConfigKey === configKey) {
      this.relayTunnel.start();
      return;
    }

    this.setRelayScreenSubscribed(false);
    this.relayTunnel?.stop('idle');
    this.relayTunnelConfigKey = configKey;

    const tunnel = new RelayTunnelClient({
      relayUrl,
      authToken: paired.authToken,
      localPcPort: () => this.server.listeningPort,
      pcCertFingerprint: () => this.security.getOrCreateIdentity().certFingerprint,
      onStateChange: (nextState, err) => {
        if (this.relayTunnel !== tunnel) return;
        this.relayState = nextState;
        this.relayError = err;
        this.broadcastState();
      },
      onPeerOnlineChange: (peerOnline) => {
        if (this.relayTunnel !== tunnel) return;
        if (peerOnline) {
          this.lastSeenAt = Date.now();
          if (!this.server.hasActiveWsClient) {
            this.transport = 'relay';
            this.isMetered = true;
          }
        } else {
          this.setRelayScreenSubscribed(false);
          if (!this.server.hasActiveWsClient && this.transport === 'relay') {
            this.transport = null;
            this.lastWsNetworkKey = null;
            this.phoneScreenState = {
              ...this.phoneScreenState,
              active: false
            };
          }
        }
        this.broadcastState();
      },
      onWsJson: (rawText) => {
        if (this.relayTunnel !== tunnel) return;
        this.server.dispatchExternalWsMessage(rawText);
      },
      onPcScreenControl: (ctrl) => {
        if (this.relayTunnel !== tunnel) return;
        if (ctrl.action === 'start') {
          this.pcScreenStreamer.setQuality('low');
          this.setRelayScreenSubscribed(true);
        } else if (ctrl.action === 'stop') {
          this.setRelayScreenSubscribed(false);
        } else if (ctrl.action === 'quality') {
          // リレー時は常に low 画質を維持する
          this.pcScreenStreamer.setQuality('low');
        }
      }
    });

    this.relayTunnel = tunnel;
    tunnel.start();
  }

  private getSnapshot(): LinkFlowStateSnapshot {
    const identity = this.security.getOrCreateIdentity();
    const paired = this.security.getPairedDevice();
    const net = this.discovery.getNetworkSnapshot();
    const relayConnected = Boolean(!this.server?.hasActiveWsClient && this.relayTunnel?.isConnected());

    const connection: ConnectionState = {
      wsConnected: this.wsConnected || relayConnected,
      transport: this.transport ?? (relayConnected ? 'relay' : net.resolvedTransport),
      isMetered: this.isMetered,
      androidReachable: net.androidReachable || relayConnected,
      activeHost: net.activeHost ?? (relayConnected ? RELAY_VIRTUAL_HOST : null),
      lastKnockAt: net.lastKnockAt,
      lastSeenAt: this.lastSeenAt,
      pcHosts: net.pcHosts,
      tetheringGatewayIp: net.tetheringGatewayIp,
      relayState: this.relayState,
      relayError: this.relayError
    };

    const cursorStatus = this.seamlessCursor.getStatus();
    const scrcpyCached = this.scrcpyManager.getCachedStatus();
    const effectiveScrcpyStatus = {
      ...scrcpyCached,
      cursorRunning: cursorStatus.standby || cursorStatus.active
    };

    return {
      pcId: identity.pcId,
      pcName: identity.pcName,
      certFingerprint: identity.certFingerprint,
      pairedDevice: toPublicPairedDevice(paired),
      connection,
      settings: this.security.getSettings(),
      history: [...this.history],
      deviceStatus: this.lowBattery.getStatus(),
      notifications: this.notificationMirror.getNotifications(),
      clipboardHistory: this.clipboardSync.getHistory(),
      phoneClipboardLive: this.phoneClipboardWatcher?.isActive() ?? false,
      findPhoneActive: this.findPhoneActive,
      phoneScreenState: { ...this.phoneScreenState },
      scrcpyStatus: effectiveScrcpyStatus,
      seamlessCursor: cursorStatus,
      pendingScanRequestId: this.pendingScanRequestId,
      latestScanResult: this.latestScanResult ? { ...this.latestScanResult } : null
    };
  }

  private updateTrayTooltip(): void {
    if (!this.tray) return;
    const paired = this.security.getPairedDevice();
    this.tray.setToolTip(formatTrayTooltip(paired?.deviceName, this.lowBattery.getStatus()));
  }

  private performTogglePrivacyMode(): AppSettings {
    const current = this.security.getSettings();
    const updated = this.security.updateSettings({ privacyMode: !current.privacyMode });
    this.rebuildTrayMenu?.();
    this.broadcastState();
    return updated;
  }

  private async performToggleFindPhone(action?: FindPhoneAction): Promise<boolean> {
    const nextAction: FindPhoneAction = action ?? (this.findPhoneActive ? 'stop' : 'start');
    let delivered = this.server.sendWsFindPhone(nextAction);

    if (!delivered) {
      const paired = this.security.getPairedDevice();
      const targetHost = this.resolveTargetHostOrRelay();
      if (paired && this.client && targetHost) {
        const res = await this.client.findPhone(targetHost, paired.androidPort, nextAction);
        this.findPhoneActive = res.active;
        this.rebuildTrayMenu?.();
        this.broadcastState();
        return this.findPhoneActive;
      }
    }

    if (!delivered) {
      throw new Error('Android 端末に接続できていないため、スマホの鳴動を切り替えられません');
    }

    this.findPhoneActive = nextAction === 'start';
    this.rebuildTrayMenu?.();
    this.broadcastState();
    return this.findPhoneActive;
  }

  private async performReplyNotification(key: string, text: string): Promise<boolean> {
    const trimmed = text.trim();
    if (!key || !trimmed) return false;

    if (this.server.sendWsNotificationReply(key, trimmed)) {
      return true;
    }

    const paired = this.security.getPairedDevice();
    const targetHost = this.resolveTargetHostOrRelay();
    if (!paired || !this.client || !targetHost) {
      throw new Error('Android 端末に接続できていません');
    }
    const res = await this.client.replyNotification(targetHost, paired.androidPort, key, trimmed);
    return res.ok;
  }

  /**
   * 状態スナップショットの配信を予約する。
   * 同一ティック内の連続呼び出しは 1 回の送信にまとめ、非表示/最小化中は送信を保留する。
   */
  private broadcastState(): void {
    if (this.broadcastStateScheduled) return;
    this.broadcastStateScheduled = true;
    setImmediate(() => {
      this.broadcastStateScheduled = false;
      const win = this.mainWindow;
      if (!win || win.isDestroyed() || win.webContents.isDestroyed()) {
        return;
      }
      if (!win.isVisible() || win.isMinimized()) {
        this.stateDirtyWhileHidden = true;
        return;
      }
      this.stateDirtyWhileHidden = false;
      win.webContents.send('linkflow:state-updated', this.getSnapshot());
    });
  }

  private flushPendingStateToMainWindow(): void {
    if (!this.stateDirtyWhileHidden) return;
    const win = this.mainWindow;
    if (!win || win.isDestroyed() || win.webContents.isDestroyed()) return;
    if (!win.isVisible() || win.isMinimized()) return;
    this.stateDirtyWhileHidden = false;
    win.webContents.send('linkflow:state-updated', this.getSnapshot());
  }

  private notifyEdgeDropLayout(): void {
    const edgeWin = this.edgeDrop?.getWindow();
    if (!edgeWin || edgeWin.isDestroyed() || edgeWin.webContents.isDestroyed()) return;
    edgeWin.webContents.send('linkflow:state-updated', this.getSnapshot());
  }

  private broadcastPhotoAdded(item: PhotoItem): void {
    for (const win of BrowserWindow.getAllWindows()) {
      if (!win.isDestroyed()) {
        win.webContents.send('linkflow:photo-added', item);
      }
    }
  }

  private pushHistory(record: TransferRecord): void {
    this.history = [record, ...this.history].slice(0, 100);
    this.broadcastState();
  }

  private applyOpenAtLogin(enabled: boolean): void {
    if (process.platform !== 'win32' && process.platform !== 'darwin') return;
    try {
      app.setLoginItemSettings({ openAtLogin: enabled });
    } catch {
      // 開発時など登録不可環境では無視
    }
  }

  private syncGlobalHotkeys(settings: AppSettings): void {
    globalShortcut.unregisterAll();
    if (settings.hotkeyEnabled && settings.hotkey.trim()) {
      try {
        globalShortcut.register(settings.hotkey.trim(), () => {
          void this.sendClipboardToPhone();
        });
      } catch {
        // 無効なキー指定時などは無視
      }
    }

    if (settings.seamlessCursorEnabled && settings.seamlessCursorHotkey.trim()) {
      const seamlessAcc = settings.seamlessCursorHotkey.trim();
      const quickAcc = settings.hotkeyEnabled ? settings.hotkey.trim() : '';
      if (seamlessAcc !== quickAcc) {
        try {
          const registered = globalShortcut.register(seamlessAcc, () => {
            void this.performSeamlessCursorHotkey().catch((err) => {
              notifySimple(
                'LinkFlow シームレスカーソル',
                err instanceof Error ? err.message : String(err)
              );
            });
          });
          if (!registered) {
            console.warn(`[LinkFlow] グローバルホットキーの登録に失敗しました: ${seamlessAcc}`);
          }
        } catch {
          // 無効なキー指定時などは無視
        }
      }
    }
  }

  private async tryAutoStartSeamlessStandby(): Promise<void> {
    try {
      await this.startSeamlessStandby();
    } catch {
      // 自動待機開始の失敗時は状態に保持し起動自体は継続する
    }
  }

  private startSeamlessStandby(): Promise<ScrcpyStatus> {
    if (this.seamlessStandbyPromise) {
      return this.seamlessStandbyPromise;
    }
    const task = this.runStartSeamlessStandby().finally(() => {
      if (this.seamlessStandbyPromise === task) {
        this.seamlessStandbyPromise = null;
      }
    });
    this.seamlessStandbyPromise = task;
    return task;
  }

  private async runStartSeamlessStandby(): Promise<ScrcpyStatus> {
    const settings = this.security.getSettings();
    let status = await this.scrcpyManager.getStatus();

    if (status.adbDevices.length === 0 && settings.wirelessAdbAddress.trim()) {
      status = await this.scrcpyManager.adbConnect(settings.wirelessAdbAddress.trim());
    }

    if (status.running) {
      await this.scrcpyManager.stop();
    }

    const serial = this.scrcpyManager.getPreferredAdbSerial(status);
    if (!serial) {
      throw new Error(
        'ADB 接続されたスマートフォンが見つかりません。設定の「ワイヤレス ADB（β版）」から接続してください。'
      );
    }

    const scrcpyServerPath = this.scrcpyManager.resolveScrcpyServerPath(status.executablePath);
    if (!scrcpyServerPath) {
      throw new Error(
        'scrcpy-server が見つかりません。「linkflow/pc/bin/scrcpy/scrcpy-server」の配置を確認してください。'
      );
    }

    const adbCommand = this.scrcpyManager.resolveAdbCommand(status.executablePath);
    await this.seamlessCursor.startStandby({
      serial,
      adbCommand,
      scrcpyServerPath
    });
    return this.getSnapshot().scrcpyStatus;
  }

  private async performSeamlessCursorHotkey(): Promise<SeamlessCursorStatus> {
    const settings = this.security.getSettings();
    const current = this.seamlessCursor.getStatus();
    const action = resolveSeamlessHotkeyAction(current, settings.seamlessCursorTriggerMode);

    switch (action) {
      case 'exit_to_pc':
        this.seamlessCursor.exitToPc('hotkey');
        break;
      case 'start_standby': {
        await this.startSeamlessStandby();
        const sideLabel = settings.seamlessCursorSide === 'left' ? '左端' : '右端';
        notifySimple(
          'LinkFlow シームレスカーソル',
          `待機を開始しました（PC 画面の${sideLabel}を越えるとスマートフォンへ移動します）`
        );
        break;
      }
      case 'stop_standby':
        await this.seamlessCursor.stopStandby('hotkey_stop');
        this.broadcastState();
        notifySimple('LinkFlow シームレスカーソル', '待機を停止しました');
        break;
      case 'start_and_enter':
        await this.startSeamlessStandby();
        this.seamlessCursor.enterNow();
        break;
      case 'enter_now':
        this.seamlessCursor.enterNow();
        break;
    }

    return this.getSnapshot().seamlessCursor;
  }

  private async performToggleSeamlessCursor(): Promise<SeamlessCursorStatus> {
    const current = this.seamlessCursor.getStatus();
    if (current.active) {
      this.seamlessCursor.exitToPc('toggle');
      return this.getSnapshot().seamlessCursor;
    }
    if (!current.standby) {
      await this.startSeamlessStandby();
    }
    this.seamlessCursor.enterNow();
    return this.getSnapshot().seamlessCursor;
  }

  private async performRequestCameraScan(
    mode: CameraScanMode
  ): Promise<{ ok: boolean; requestId: string; via: 'ws' | 'http' }> {
    if (!isValidCameraScanMode(mode)) {
      throw new Error('カメラ撮影モードが不正です');
    }

    const requestId = crypto.randomUUID();
    this.pendingScanRequestId = requestId;
    this.pendingScanMode = mode;
    this.broadcastState();

    if (this.server.sendWsCameraScanRequest(requestId, mode)) {
      return { ok: true, requestId, via: 'ws' };
    }

    const paired = this.security.getPairedDevice();
    const targetHost = this.resolveTargetHostOrRelay();
    if (paired && this.client && targetHost) {
      try {
        const res = await this.client.requestCameraScan(
          targetHost,
          paired.androidPort,
          requestId,
          mode
        );
        return { ok: res.ok, requestId: res.requestId, via: 'http' };
      } catch (err) {
        this.pendingScanRequestId = null;
        this.pendingScanMode = undefined;
        this.broadcastState();
        throw err;
      }
    }

    this.pendingScanRequestId = null;
    this.pendingScanMode = undefined;
    this.broadcastState();
    throw new Error('Android 端末に接続できていません');
  }

  private async sendClipboardToPhone(): Promise<void> {
    const img = clipboard.readImage();
    if (!img.isEmpty()) {
      const png = img.toPNG();
      const fileName = `clipboard_${formatTimestampPrefix(new Date())}.png`;
      await this.sendBufferToPhone(png, fileName, 'image/png', 'photo');
      return;
    }

    const text = clipboard.readText().trim();
    if (!text) {
      notifySimple('LinkFlow', 'クリップボードに送信可能な画像・URL・テキストがありません');
      return;
    }

    if (isValidHttpUrl(text)) {
      const record = await this.performSendUrl(text);
      notifySimple(
        'LinkFlow',
        record.status === 'success' ? `URL をスマホへ送信しました: ${text}` : `URL 送信失敗: ${record.detail}`
      );
      return;
    }

    const buf = Buffer.from(text, 'utf8');
    const fileName = `clipboard_${formatTimestampPrefix(new Date())}.txt`;
    await this.sendBufferToPhone(buf, fileName, 'text/plain', 'file');
  }

  private async sendBufferToPhone(
    buffer: Buffer,
    fileName: string,
    mimeType: string,
    kind: TransferKind
  ): Promise<TransferRecord> {
    const paired = this.security.getPairedDevice();
    const targetHost = this.resolveTargetHostOrRelay();
    if (!paired || !this.client || !targetHost) {
      const errRec: TransferRecord = {
        id: crypto.randomUUID(),
        direction: 'send',
        kind,
        name: fileName,
        size: buffer.length,
        status: 'error',
        detail: 'Android 端末に接続できていません',
        timestamp: Date.now()
      };
      this.pushHistory(errRec);
      notifySimple('LinkFlow 送信失敗', errRec.detail ?? '');
      return errRec;
    }

    try {
      const res = await this.client.uploadFile(targetHost, paired.androidPort, {
        buffer,
        fileName,
        mimeType,
        kind
      });
      const rec: TransferRecord = {
        id: res.transferId,
        direction: 'send',
        kind,
        name: fileName,
        size: buffer.length,
        savedPath: res.savedPath,
        status: 'success',
        detail:
          targetHost === RELAY_VIRTUAL_HOST
            ? 'スマートフォンへ送信しました（クラウド中継）'
            : `スマートフォンへ送信しました (${targetHost})`,
        timestamp: Date.now()
      };
      this.pushHistory(rec);
      notifySimple('LinkFlow 送信完了', fileName);
      return rec;
    } catch (err) {
      const message = err instanceof Error ? err.message : String(err);
      const errRec: TransferRecord = {
        id: crypto.randomUUID(),
        direction: 'send',
        kind,
        name: fileName,
        size: buffer.length,
        status: 'error',
        detail: message,
        timestamp: Date.now()
      };
      this.pushHistory(errRec);
      notifySimple('LinkFlow 送信エラー', message);
      return errRec;
    }
  }

  private async performSendFiles(filePaths: string[]): Promise<TransferRecord[]> {
    const results: TransferRecord[] = [];
    const settings = this.security.getSettings();
    const paired = this.security.getPairedDevice();
    const targetHost = this.resolveTargetHostOrRelay();

    for (const filePath of filePaths) {
      if (!filePath || !fs.existsSync(filePath)) continue;
      const stat = fs.statSync(filePath);
      if (!stat.isFile()) continue;

      const fileName = path.basename(filePath);
      const kind = guessTransferKind(fileName);

      if (kind === 'apk') {
        try {
          const apkRes = await sendApk({
            apkPath: filePath,
            adbSilentInstall: settings.adbSilentInstall,
            targetHost,
            targetPort: paired?.androidPort ?? 51821,
            client: this.client
          });
          const rec: TransferRecord = {
            id: apkRes.uploadResponse?.transferId ?? crypto.randomUUID(),
            direction: 'send',
            kind: 'apk',
            name: fileName,
            size: stat.size,
            savedPath: apkRes.uploadResponse?.savedPath,
            status: 'success',
            detail: apkRes.detail,
            timestamp: Date.now()
          };
          this.pushHistory(rec);
          results.push(rec);
          notifySimple('LinkFlow APK 送信完了', apkRes.detail);
        } catch (err) {
          const message = err instanceof Error ? err.message : String(err);
          const rec: TransferRecord = {
            id: crypto.randomUUID(),
            direction: 'send',
            kind: 'apk',
            name: fileName,
            size: stat.size,
            status: 'error',
            detail: message,
            timestamp: Date.now()
          };
          this.pushHistory(rec);
          results.push(rec);
        }
        continue;
      }

      if (!paired || !this.client || !targetHost) {
        const rec: TransferRecord = {
          id: crypto.randomUUID(),
          direction: 'send',
          kind,
          name: fileName,
          size: stat.size,
          status: 'error',
          detail: 'Android 端末への接続先が見つかりません',
          timestamp: Date.now()
        };
        this.pushHistory(rec);
        results.push(rec);
        continue;
      }

      try {
        const uploadRes = await this.client.uploadFile(targetHost, paired.androidPort, {
          filePath,
          fileName,
          mimeType: guessMimeType(fileName),
          kind
        });
        const rec: TransferRecord = {
          id: uploadRes.transferId,
          direction: 'send',
          kind,
          name: fileName,
          size: stat.size,
          savedPath: uploadRes.savedPath,
          status: 'success',
          detail:
            targetHost === RELAY_VIRTUAL_HOST
              ? 'スマートフォンへ送信しました（クラウド中継）'
              : `スマートフォンへ送信しました (${targetHost})`,
          timestamp: Date.now()
        };
        this.pushHistory(rec);
        results.push(rec);
      } catch (err) {
        const message = err instanceof Error ? err.message : String(err);
        const rec: TransferRecord = {
          id: crypto.randomUUID(),
          direction: 'send',
          kind,
          name: fileName,
          size: stat.size,
          status: 'error',
          detail: message,
          timestamp: Date.now()
        };
        this.pushHistory(rec);
        results.push(rec);
      }
    }

    return results;
  }

  private async performSendUrl(rawUrl: string): Promise<TransferRecord> {
    const trimmed = rawUrl.trim();
    if (!isValidHttpUrl(trimmed)) {
      const rec: TransferRecord = {
        id: crypto.randomUUID(),
        direction: 'send',
        kind: 'url',
        name: rawUrl,
        url: rawUrl,
        status: 'error',
        detail: 'http:// または https:// の URL のみ送信できます',
        timestamp: Date.now()
      };
      this.pushHistory(rec);
      return rec;
    }

    const paired = this.security.getPairedDevice();
    const targetHost = this.resolveTargetHostOrRelay();

    if (paired && this.client && targetHost) {
      try {
        await this.client.openUrl(targetHost, paired.androidPort, trimmed);
        const rec: TransferRecord = {
          id: crypto.randomUUID(),
          direction: 'send',
          kind: 'url',
          name: trimmed,
          url: trimmed,
          status: 'success',
          detail:
            targetHost === RELAY_VIRTUAL_HOST
              ? 'クラウド中継でスマートフォンへ送信しました'
              : 'HTTPS でスマホへ送信しました',
          timestamp: Date.now()
        };
        this.pushHistory(rec);
        return rec;
      } catch {
        // WS フォールバックを試行
      }
    }

    if (this.server.sendWsOpenUrl(trimmed)) {
      const rec: TransferRecord = {
        id: crypto.randomUUID(),
        direction: 'send',
        kind: 'url',
        name: trimmed,
        url: trimmed,
        status: 'success',
        detail: 'WebSocket でスマホへ送信しました',
        timestamp: Date.now()
      };
      this.pushHistory(rec);
      return rec;
    }

    const rec: TransferRecord = {
      id: crypto.randomUUID(),
      direction: 'send',
      kind: 'url',
      name: trimmed,
      url: trimmed,
      status: 'error',
      detail: 'スマホに接続できていないため URL を送信できませんでした',
      timestamp: Date.now()
    };
    this.pushHistory(rec);
    return rec;
  }

  private async ensureCachedFullPhoto(photo: PhotoItem): Promise<string> {
    const safeName = sanitizeFileName(photo.name || `${photo.id}.jpg`);
    const cachedPath = path.join(this.photoCacheDir, `${sanitizeFileName(photo.id)}_${safeName}`);
    if (fs.existsSync(cachedPath)) {
      return cachedPath;
    }

    const paired = this.security.getPairedDevice();
    const targetHost = this.resolveTargetHostOrRelay();
    if (!paired || !this.client || !targetHost) {
      throw new Error('スマホに接続できていません');
    }

    const { buffer } = await this.client.fetchPhotoFull(targetHost, paired.androidPort, photo.id);
    fs.writeFileSync(cachedPath, buffer);
    return cachedPath;
  }

  private registerIpcHandlers(): void {
    ipcMain.handle('linkflow:get-state', () => this.getSnapshot());

    ipcMain.handle('linkflow:generate-pairing', async (): Promise<PairingDisplayInfo> => {
      const identity = this.security.getOrCreateIdentity();
      const { pcHosts } = this.discovery.refreshLocalHosts();
      const { token, expiresAt } = this.security.issuePairToken();
      const settings = this.security.getSettings();
      const trimmedRelayUrl = settings.relayUrl.trim();

      const payload: PairingQrPayload = {
        v: PROTOCOL_VERSION,
        pcId: identity.pcId,
        pcName: identity.pcName,
        hosts: pcHosts.length > 0 ? pcHosts : ['127.0.0.1'],
        port: this.server.listeningPort,
        pairToken: token,
        certFingerprint: identity.certFingerprint,
        ...(trimmedRelayUrl && isValidHttpUrl(trimmedRelayUrl) ? { relayUrl: trimmedRelayUrl } : {})
      };

      const uri = encodePairingUri(payload);
      const qrDataUrl = await QRCode.toDataURL(uri, {
        width: 240,
        margin: 2
      });

      return {
        uri,
        qrDataUrl,
        expiresAt,
        pcId: identity.pcId,
        pcName: identity.pcName,
        certFingerprint: identity.certFingerprint,
        hosts: payload.hosts
      };
    });

    ipcMain.handle('linkflow:unpair-device', async () => {
      await this.seamlessCursor.stopStandby('unpaired');
      this.setRelayScreenSubscribed(false);
      this.relayTunnel?.stop('idle');
      this.relayTunnel = null;
      this.relayTunnelConfigKey = null;
      this.relayError = null;
      this.security.clearPairedDevice();
      this.syncRelayConnection();
      this.thumbCache.clear();
      this.client?.setRelayRequester(null);
      this.client?.destroy();
      this.client = null;
      this.wsConnected = false;
      this.transport = null;
      this.lastDeviceStatusKey = null;
      this.lastWsNetworkKey = null;
      this.findPhoneActive = false;
      this.phoneScreenState = { active: false, width: 0, height: 0, reason: null };
      this.pendingScanRequestId = null;
      this.pendingScanMode = undefined;
      this.latestScanResult = null;
      this.lowBattery.clearStatus();
      this.notificationMirror.clearAll();
      this.updateTrayTooltip();
      this.rebuildTrayMenu?.();
      this.broadcastState();
      return this.getSnapshot();
    });

    ipcMain.handle('linkflow:update-settings', (_event, partial: Partial<AppSettings>) => {
      const updated = this.security.updateSettings(partial);
      if (partial.openAtLogin !== undefined) {
        this.applyOpenAtLogin(updated.openAtLogin);
      }
      if (
        partial.hotkey !== undefined ||
        partial.hotkeyEnabled !== undefined ||
        partial.seamlessCursorEnabled !== undefined ||
        partial.seamlessCursorHotkey !== undefined
      ) {
        this.syncGlobalHotkeys(updated);
      }
      if (partial.clipboardSyncEnabled === true) {
        this.clipboardSync.captureBaseline();
      }
      if (partial.clipboardSyncEnabled !== undefined || partial.scrcpyPath !== undefined) {
        void this.phoneClipboardWatcher.check();
      }
      if (
        partial.seamlessCursorEnabled !== undefined ||
        partial.seamlessCursorTriggerMode !== undefined ||
        partial.seamlessCursorSide !== undefined ||
        partial.seamlessCursorHotkey !== undefined ||
        partial.seamlessCursorBackend !== undefined
      ) {
        this.seamlessCursor.syncHookConfig();
      }
      if (
        partial.edgeDropEnabled !== undefined ||
        partial.edgeDropSide !== undefined ||
        partial.edgeDropVerticalPos !== undefined ||
        partial.edgeDropHeight !== undefined
      ) {
        this.edgeDrop.syncSettings(
          updated.edgeDropEnabled,
          updated.edgeDropSide,
          updated.edgeDropVerticalPos,
          updated.edgeDropHeight
        );
        this.notifyEdgeDropLayout();
      }
      if (partial.relayEnabled !== undefined || partial.relayUrl !== undefined) {
        this.syncRelayConnection();
      }
      if (partial.scrcpyPath !== undefined) {
        this.scrcpyManager.clearExecutableCache();
        void this.scrcpyManager.refreshStatus().then(() => this.broadcastState());
      }
      if (
        partial.privacyMode !== undefined ||
        partial.edgeDropEnabled !== undefined ||
        partial.seamlessCursorEnabled !== undefined
      ) {
        this.rebuildTrayMenu?.();
      }
      this.broadcastState();
      return updated;
    });

    ipcMain.handle('linkflow:pick-folder', async (_event, kind: 'photos' | 'downloads') => {
      const current = this.security.getSettings();
      const defaultPath = kind === 'photos' ? current.photosDir : current.downloadsDir;
      const res = await dialog.showOpenDialog({
        title: kind === 'photos' ? '写真の保存先フォルダを選択' : 'ファイルの保存先フォルダを選択',
        defaultPath,
        properties: ['openDirectory', 'createDirectory']
      });
      if (res.canceled || res.filePaths.length === 0) return null;
      return res.filePaths[0];
    });

    ipcMain.handle('linkflow:send-files', (_event, filePaths: string[]) =>
      this.performSendFiles(filePaths)
    );

    ipcMain.handle('linkflow:send-url', (_event, url: string) => this.performSendUrl(url));

    ipcMain.handle('linkflow:fetch-recent-photos', async (_event, limit = 24) => {
      const paired = this.security.getPairedDevice();
      const targetHost = this.resolveTargetHostOrRelay();
      if (!paired || !this.client || !targetHost) {
        throw new Error('Android 端末に接続できていません');
      }

      const recent = await this.client.fetchRecentPhotos(targetHost, paired.androidPort, limit);
      const prevMetered = this.isMetered;
      this.isMetered = recent.isMetered;

      // 取得済みはキャッシュから返し、未取得分だけ最大 4 並列で取りに行く
      const items: PhotoTrayItem[] = await mapWithConcurrency(
        recent.items,
        PHOTO_THUMB_CONCURRENCY,
        async (item) => {
          // MediaStore の _ID は端末内で安定。編集で内容が変わった場合に備えサイズも鍵に含める
          const cacheKey = `${item.id}:${item.size}`;
          const cached = this.thumbCache.get(cacheKey);
          if (cached) return { ...item, thumbDataUrl: cached };
          try {
            const thumb = await this.client!.fetchPhotoThumb(targetHost, paired.androidPort, item.id);
            const thumbDataUrl = `data:${thumb.contentType};base64,${thumb.buffer.toString('base64')}`;
            this.thumbCache.set(cacheKey, thumbDataUrl);
            return { ...item, thumbDataUrl };
          } catch {
            return { ...item };
          }
        }
      );

      // 状態に載る isMetered が変わったときだけ配信する
      if (prevMetered !== this.isMetered) {
        this.broadcastState();
      }
      return {
        isMetered: recent.isMetered,
        items
      };
    });

    ipcMain.handle('linkflow:fetch-photo-full-and-copy', async (_event, photo: PhotoItem) => {
      const existing = this.inFlightPhotoDownloads.get(photo.id);
      if (existing) {
        return existing;
      }

      const task = (async (): Promise<{ savedPath: string; copied: boolean }> => {
        const paired = this.security.getPairedDevice();
        const targetHost = this.resolveTargetHostOrRelay();
        if (!paired || !this.client || !targetHost) {
          throw new Error('Android 端末に接続できていません');
        }

        const { buffer } = await this.client.fetchPhotoFull(targetHost, paired.androidPort, photo.id);
        const saved = this.transfer.saveReceivedFile({
          transferId: crypto.randomUUID(),
          rawFileName: photo.name || `${photo.id}.jpg`,
          mimeType: photo.mimeType || 'image/jpeg',
          kind: 'photo',
          data: buffer
        });

        let copied = saved.copiedToClipboard;
        if (!copied) {
          const img = nativeImage.createFromPath(saved.savedPath);
          if (!img.isEmpty()) {
            clipboard.writeImage(img);
            copied = true;
          }
        }
        if (copied) {
          this.clipboardSync.syncCurrentImageBaseline();
        }

        this.pushHistory({
          id: saved.transferId,
          direction: 'receive',
          kind: 'photo',
          name: photo.name,
          size: buffer.length,
          savedPath: saved.savedPath,
          status: 'success',
          detail: copied ? '原本取得・クリップボードへコピー済み' : '原本を保存しました',
          timestamp: Date.now()
        });

        return { savedPath: saved.savedPath, copied };
      })();

      this.inFlightPhotoDownloads.set(photo.id, task);
      try {
        return await task;
      } finally {
        this.inFlightPhotoDownloads.delete(photo.id);
      }
    });

    ipcMain.handle('linkflow:start-photo-drag', async (event, photo: PhotoItem) => {
      const cachedPath = await this.ensureCachedFullPhoto(photo);
      let icon = nativeImage.createFromPath(cachedPath);
      if (icon.isEmpty()) {
        icon = nativeImage.createFromDataURL(TRAY_ICON_PNG);
      } else {
        icon = icon.resize({ width: 96 });
      }
      event.sender.startDrag({
        file: cachedPath,
        icon
      });
    });

    ipcMain.handle('linkflow:open-saved-path', (_event, targetPath: string) => {
      if (targetPath && fs.existsSync(targetPath)) {
        shell.showItemInFolder(targetPath);
      }
    });

    ipcMain.handle('linkflow:trigger-knock', async () => {
      await this.discovery.knockOnce(this.server.listeningPort);
      return this.getSnapshot().connection;
    });

    ipcMain.handle('linkflow:edge-drop-set-expanded', (_event, expanded: boolean) => {
      this.edgeDrop.setExpanded(expanded);
    });

    ipcMain.handle('linkflow:send-clipboard-text', async (_event, text: string) => {
      const item = await this.clipboardSync.sendManualText(text);
      this.broadcastState();
      return item;
    });

    ipcMain.handle('linkflow:reply-notification', (_event, key: string, text: string) =>
      this.performReplyNotification(key, text)
    );

    ipcMain.handle('linkflow:dismiss-notification', (_event, key: string) => {
      if (this.notificationMirror.dismiss(key)) {
        this.broadcastState();
      }
    });

    ipcMain.handle('linkflow:toggle-find-phone', (_event, action?: FindPhoneAction) =>
      this.performToggleFindPhone(action)
    );

    ipcMain.handle('linkflow:toggle-privacy-mode', () => this.performTogglePrivacyMode());

    ipcMain.handle('linkflow:launch-scrcpy', async () => {
      await this.seamlessCursor.stopStandby('mirror_launched');
      const settings = this.security.getSettings();
      return this.scrcpyManager.launch({ audioEnabled: settings.scrcpyAudioEnabled });
    });

    ipcMain.handle('linkflow:stop-scrcpy', () => this.scrcpyManager.stop());

    ipcMain.handle('linkflow:get-scrcpy-status', async () => {
      await this.scrcpyManager.getStatus();
      return this.getSnapshot().scrcpyStatus;
    });

    ipcMain.handle('linkflow:adb-pair', (_event, hostPort: string, pairingCode: string) =>
      this.scrcpyManager.adbPair(hostPort, pairingCode)
    );

    ipcMain.handle('linkflow:adb-connect', async (_event, hostPort: string) => {
      const status = await this.scrcpyManager.adbConnect(hostPort);
      this.security.updateSettings({ wirelessAdbAddress: hostPort.trim() });
      const settings = this.security.getSettings();
      if (settings.seamlessCursorEnabled && status.adbDevices.length > 0 && !status.running) {
        await this.tryAutoStartSeamlessStandby();
      }
      void this.phoneClipboardWatcher.check();
      this.broadcastState();
      return this.getSnapshot().scrcpyStatus;
    });

    ipcMain.handle('linkflow:adb-disconnect', async (_event, hostPort?: string) => {
      await this.seamlessCursor.stopStandby('adb_disconnected');
      await this.scrcpyManager.adbDisconnect(hostPort);
      this.broadcastState();
      return this.getSnapshot().scrcpyStatus;
    });

    ipcMain.handle('linkflow:adb-enable-tcpip', async (_event, targetIp?: string) => {
      const res = await this.scrcpyManager.enableTcpip5555(targetIp);
      if (res.address) {
        this.security.updateSettings({ wirelessAdbAddress: res.address });
        const settings = this.security.getSettings();
        if (settings.seamlessCursorEnabled && res.status.adbDevices.length > 0 && !res.status.running) {
          await this.tryAutoStartSeamlessStandby();
        }
        void this.phoneClipboardWatcher.check();
        this.broadcastState();
      }
      return {
        ...res,
        status: this.getSnapshot().scrcpyStatus
      };
    });

    ipcMain.handle('linkflow:launch-scrcpy-cursor', () => this.startSeamlessStandby());

    ipcMain.handle('linkflow:stop-scrcpy-cursor', async () => {
      await this.seamlessCursor.stopStandby('user_stop');
      this.broadcastState();
      return this.getSnapshot().scrcpyStatus;
    });

    ipcMain.handle('linkflow:toggle-seamless-cursor', () =>
      this.performToggleSeamlessCursor()
    );

    ipcMain.handle('linkflow:request-camera-scan', (_event, mode: CameraScanMode) =>
      this.performRequestCameraScan(mode)
    );

    ipcMain.handle('linkflow:run-connection-diagnostics', () => {
      const settings = this.security.getSettings();
      return runConnectionDiagnostics({
        pairedDevice: this.security.getPairedDevice(),
        relayEnabled: settings.relayEnabled,
        relayUrl: settings.relayUrl,
        relayPeerOnline: this.relayTunnel?.isConnected() ?? false,
        serverListening: true,
        pcPort: this.server.listeningPort,
        client: this.client
      });
    });
  }

  private createMainWindow(): void {
    const win = new BrowserWindow({
      width: 980,
      height: 700,
      minWidth: 760,
      minHeight: 540,
      center: true,
      // 起動時の白/黒のちらつきを防ぐため、OS のテーマに合わせた背景色を先に塗る
      backgroundColor: nativeTheme.shouldUseDarkColors ? '#000000' : '#F5F5F7',
      title: `LinkFlow (${os.hostname()})`,
      icon: nativeImage.createFromDataURL(TRAY_ICON_PNG),
      webPreferences: {
        preload: this.preloadPath,
        contextIsolation: true,
        nodeIntegration: false
      }
    });

    win.setMenuBarVisibility(false);

    win.once('ready-to-show', () => {
      if (!win.isDestroyed()) {
        win.show();
        win.focus();
        this.flushPendingStateToMainWindow();
      }
    });

    win.on('show', () => {
      this.flushPendingStateToMainWindow();
    });

    win.on('restore', () => {
      this.flushPendingStateToMainWindow();
    });

    if (this.devServerUrl) {
      void win.loadURL(this.devServerUrl);
    } else {
      void win.loadFile(this.distHtmlPath);
    }

    // 閉じたらウィンドウを破棄してメモリを解放する（再表示時は showMainWindow が作り直す）
    win.on('closed', () => {
      if (this.mainWindow === win) {
        this.mainWindow = null;
      }
    });

    this.mainWindow = win;
  }

  private createTray(): void {
    const icon = nativeImage.createFromDataURL(TRAY_ICON_PNG);
    const tray = new Tray(icon);
    this.tray = tray;
    this.updateTrayTooltip();

    const rebuildMenu = () => {
      const settings = this.security.getSettings();
      const menu = Menu.buildFromTemplate([
        {
          label: 'LinkFlow を開く',
          click: () => this.showMainWindow()
        },
        {
          label: 'プライバシーモード切替',
          type: 'checkbox',
          checked: settings.privacyMode,
          click: () => {
            this.performTogglePrivacyMode();
          }
        },
        {
          label: this.findPhoneActive ? 'スマホの鳴動を止める' : 'スマホを鳴らして探す',
          click: () => {
            void this.performToggleFindPhone().catch((err) => {
              notifySimple(
                'LinkFlow',
                err instanceof Error ? err.message : 'スマホの鳴動操作に失敗しました'
              );
            });
          }
        },
        {
          label: (() => {
            const cursorStatus = this.seamlessCursor.getStatus();
            if (cursorStatus.active) {
              return 'スマートフォン操作を終了して PC へ戻る（β版）';
            }
            if (cursorStatus.standby) {
              return settings.seamlessCursorTriggerMode === 'hotkey_only'
                ? '今すぐスマートフォンへカーソル移動（β版）'
                : 'シームレスカーソル待機を停止（β版）';
            }
            return 'シームレスカーソル待機を開始（β版）';
          })(),
          enabled: settings.seamlessCursorEnabled,
          click: () => {
            void this.performSeamlessCursorHotkey().catch((err) => {
              notifySimple(
                'LinkFlow シームレスカーソル',
                err instanceof Error ? err.message : String(err)
              );
            });
          }
        },
        {
          label: settings.edgeDropEnabled ? 'エッジドロップを無効にする' : 'エッジドロップを有効にする',
          click: () => {
            const next = this.security.updateSettings({
              edgeDropEnabled: !settings.edgeDropEnabled
            });
            this.edgeDrop.syncSettings(
              next.edgeDropEnabled,
              next.edgeDropSide,
              next.edgeDropVerticalPos,
              next.edgeDropHeight
            );
            this.broadcastState();
            rebuildMenu();
          }
        },
        { type: 'separator' },
        {
          label: '終了',
          click: () => {
            this.shutdown();
            app.quit();
          }
        }
      ]);
      tray.setContextMenu(menu);
    };

    this.rebuildTrayMenu = rebuildMenu;
    rebuildMenu();
    tray.on('click', () => this.showMainWindow());
  }
}

const gotLock = app.requestSingleInstanceLock();
if (!gotLock) {
  app.quit();
} else {
  const controller = new LinkFlowAppController();

  app.setAppUserModelId('com.linkflow.pc');

  app.on('second-instance', () => {
    controller.showMainWindow();
  });

  app.whenReady().then(() => {
    void controller.init().catch((err) => {
      console.error('LinkFlow 初期化エラー:', err);
      dialog.showErrorBox('LinkFlow 起動エラー', err instanceof Error ? err.message : String(err));
      app.quit();
    });
  });

  app.on('before-quit', () => {
    controller.shutdown();
  });

  app.on('window-all-closed', () => {
    // タスクトレイ常駐のためウィンドウ全閉時も終了しない
  });
}
