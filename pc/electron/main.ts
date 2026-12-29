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
  powerMonitor,
  shell,
  Tray
} from 'electron';
import QRCode from 'qrcode';
import { sendApk } from './apkInstaller';
import { RELAY_VIRTUAL_HOST } from './client';
import {
  ClipboardSyncManager,
  resolveClipboardPollIntervalMs,
  shouldRunClipboardPolling
} from './clipboardSync';
import { PhoneClipboardWatcher } from './phoneClipboardWatcher';
import { DeviceSession, type DeviceSessionHooks } from './deviceSession';
import { DiscoveryManager, runConnectionDiagnostics } from './discovery';
import { resolveRendererDirName } from './edition';
import {
  collectDeviceInfo,
  describeTransportForFeedback,
  sendFeedback,
  type FeedbackPreview,
  type FeedbackSendRequest
} from './feedback';
import { getEdition, getFeatures } from './editionRuntime';
import { EdgeDropWindowManager } from './edgeDropWindow';
import { LaserPointerWindowManager } from './laserPointerWindow';
import { P2pWindowHost } from './p2pWindowHost';
import { formatTrayTooltip, NotificationMirrorManager } from './phase2Features';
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
  type TransferKind
} from './protocol';
import { PcScreenStreamer } from './pcScreenStreamer';
import { PresentationQuiet } from './presentationQuiet';
import { transferActivity } from './transferActivity';
import { canSelfUpdate, createElectronUpdaterBackend, UpdateManager, type UpdatePhase } from './updater';
import { LruCache, mapWithConcurrency } from './photoThumbCache';
import { RemoteControlManager } from './remoteControl';
import { ScrcpyManager } from './scrcpyManager';
import { resolveSeamlessHotkeyAction, SeamlessUhidCursorService } from './seamlessCursor';
import {
  DEFAULT_RELAY_URL,
  MAX_PAIRED_DEVICES,
  PairedDeviceLimitError,
  SecurityManager,
  toPublicPairedDevice
} from './security';
import { LinkFlowServer } from './server';
import { canUsePairingRelay, PairingRelayManager } from './pairingRelay';
import { PAIR_PROOF_VERSION } from './pairProof';
import { RelayTunnelClient } from './relayTunnel';
import { isRunnableFile } from './runnableFile';
import { defaultShowNotification, formatTimestampPrefix, TransferManager } from './transfer';
import {
  APP_USER_MODEL_ID,
  buildLoginItemSettings,
  buildWindowsAppDetails,
  isPackagedLayout,
  resolveWindowIconPath
} from './windowIcon';
import type {
  AppSettings,
  ConnectionState,
  LinkFlowStateSnapshot,
  PairingDisplayInfo,
  PhotoTrayItem,
  ScanResultInfo,
  ScrcpyStatus,
  SeamlessCursorStatus,
  TransferRecord
} from './types';

// アプリのアイコン（黒地に白の行き来する矢印）。タスクトレイ用の 32px と、ウィンドウ・タスクバー用の 256px
const TRAY_ICON_PNG =
  'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAACAAAAAgCAYAAABzenr0AAAD+UlEQVR42s1XzUsjZxj/vR8zSTQmUgwmOmpsK3ja4kUouxJYDx5avVp0KRS25Lx/gSvoNWehC4WSIN4E6dGtwcUePHWvpW6iWYwfrGZWgkzmfZ8ekgnaVRM1tn3gOcwww/N7vn8PA4C5uTk+Pz+vAbDx8W9+cN3K945z/pVSOgwQw72EkRC8ZJr+P6Q0fllf//VnAOTZZMAcB+b1kyfjnwshfjo9/fC0WHwP2y7BdV0AhHsCgJQSoVAY0WgvOjs/e62U+vHNm/UdYI4zAEgkEnGl5O+53F/RQiGnADAAHK0VDYAsKy7i8S+KQrhfZ7PZHEskElJr4/W7d3+OFQr5CmPMAAAiaql1xqqZJKKKZQ0Yg4NDm5xXnnIh/M9s+3SsUMi7jDGDiFpu3HOIiMAYMwqFvGvbp2NC+J9x11XP9/cL9AAhv0n4/n6BXFc9l47jPLLtEquifHjLNRvMtkvMcZxHXGvVoZRbLdd7VrwQAkKIRhAAgCnlQmvVIVvpnVKqGl/OobVuLhetqnDGGGZmZjA7OwutNaRszjd5l1a65EHN276+PmQymWrDa43l5WVIKWvDrAURYIzVW+miKqVARNjd3cXi4iIAIJPJIJlMwnXdhjUhenv7XxaL75vKWVdXF9rb22GaJvx+f10DgQACgQA2NjYQiUQwMjKCqakp2LaNra0tcM4/mS1CCMRivY1T4IV4eHgY29vb4JzXi+2q9JTL5brXqVQKR0dHSKfTEEJc+Z9sJvSccziOg2KxiO7u7mvrgTGGYDCIk5MTKKXgOA5KpdLdi5AxVke9s7ODoaEhBINBb6TeOAuICJVKBWdnZ5da9FYAiAjBYBCGYdTBKKWuNO6B+qfHXvHeKgJeviYnJ7G0tATTNCGEgM/nw3XLynt3cHCAiYkJ5HK5SxG8UwrC4TB6enrqz4eHh2hra8N161oIgWg0CtM0obUG5/xug0gpBc450uk0IpEIUqkUlFJYXV3Fixcv4PP5rgRhGAaICMfHx/WB1FBGRx+TYRhU2xKXVAhBACiZTJLWmoiIFhYWrvz2ojLGGn5jGAaNjj6mGwEAICklAaDp6WnypL+/nxhjJIQgxtgn2sj4RQAN54DrupBSYmVlBeVyGR0dHdjb27uxtW4jTS0j13XBOcfa2lrrqVHTlFbrJgnHLQFwLj4KIWtUhTUkHPcPe5X9CSHBufjITdN8GwqFa9X78JzQY+ehUJhM03zLpRSvYjGL1Q6Hf0t0LGYxKcUrrtR5OhTq3LSsAUlEFY9etd5z5u2FimUNyFCoc1Op87TI5/N6cLDvt3C46zutKWzbp+pislp8mmnList4/MuiEO632Wz2w//jOP0vz/O/AT9/SgtaqvDoAAAAAElFTkSuQmCC';
const APP_ICON_PNG =
  'data:image/png;base64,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';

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

/** スマホが発表モードの間は true になり、PC の通知（ポップアップ）を出さない */
const presentationQuiet = new PresentationQuiet();

function notifySimple(title: string, body: string, onClick?: () => void): void {
  if (presentationQuiet.isQuiet()) return;
  try {
    if (Notification.isSupported()) {
      const notification = new Notification({ title, body });
      if (onClick) notification.on('click', onClick);
      notification.show();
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
  /** QR ペアリング中だけ動く、中継経由のペアリング待機 */
  private readonly pairingRelay = new PairingRelayManager((o) => new RelayTunnelClient(o));
  private discovery!: DiscoveryManager;
  private edgeDrop!: EdgeDropWindowManager;
  private laserPointer!: LaserPointerWindowManager;
  private clipboardSync!: ClipboardSyncManager;
  private remoteControl!: RemoteControlManager;
  private notificationMirror!: NotificationMirrorManager;
  private pcScreenStreamer!: PcScreenStreamer;
  private scrcpyManager!: ScrcpyManager;
  /** β版機能（ADB でのクリップボード即時同期）。Store 版では作らない */
  private phoneClipboardWatcher: PhoneClipboardWatcher | null = null;
  private seamlessCursor!: SeamlessUhidCursorService;
  /** 版（Git / Store）。Store 版では β版機能を起動しない */
  private readonly edition = getEdition();
  private readonly features = getFeatures();
  /** ペアリング済みの端末ごとの接続（キーは deviceId）。全端末が同時につながる */
  private readonly sessions = new Map<string, DeviceSession>();

  private systemSuspended = false;
  private screenLocked = false;
  private onBattery = false;
  private history: TransferRecord[] = [];
  private pendingScanRequestId: string | null = null;
  private pendingScanMode: CameraScanMode | undefined = undefined;
  private latestScanResult: ScanResultInfo | null = null;
  private rebuildTrayMenu: (() => void) | null = null;
  private seamlessStandbyPromise: Promise<ScrcpyStatus> | null = null;
  private photoCacheDir = '';
  private stateDirtyWhileHidden = false;
  /** 自動更新（MSIX・ソースから起動したときは何もしない） */
  private readonly updates = new UpdateManager({
    currentVersion: app.getVersion(),
    backend: canSelfUpdate(this.features.selfUpdate, app.isPackaged, process.resourcesPath)
      ? createElectronUpdaterBackend()
      : null,
    isAutoCheckEnabled: () => this.security.getSettings().autoUpdateEnabled,
    isQuiet: () => presentationQuiet.isQuiet(),
    isBusy: () => transferActivity.isBusy(),
    onChanged: () => this.onUpdateChanged(),
    onReady: (version) =>
      notifySimple(
        `LinkFlow ${version} に更新できます`,
        '次に LinkFlow を終了したときに更新します。すぐ更新するときは、ここを押してください。',
        () => this.showMainWindow()
      )
  });

  private readonly devServerUrl = process.env.VITE_DEV_SERVER_URL;
  private readonly appRootDir = path.resolve(__dirname, '..');
  private readonly appIconIcoPath = path.resolve(__dirname, '..', 'assets', 'icon.ico');
  private readonly distHtmlPath = path.resolve(
    __dirname,
    '..',
    resolveRendererDirName(path.basename(__dirname)),
    'index.html'
  );
  private readonly preloadPath = path.resolve(__dirname, 'preload.js');

  /** 端末セッションが本体へ依頼・通知する窓口 */
  private readonly sessionHooks: DeviceSessionHooks = {
    getSettings: () => this.security.getSettings(),
    getLocalPcPort: () => this.server.listeningPort,
    getPcCertFingerprint: () => this.security.getOrCreateIdentity().certFingerprint,
    isSystemSuspended: () => this.systemSuspended,
    hasDirectWs: (deviceId) => this.server?.hasActiveWsClientFor(deviceId) ?? false,
    dispatchWs: (deviceId, rawText) => this.server.dispatchExternalWsMessage(rawText, deviceId),
    onChanged: () => {
      this.syncClipboardPolling();
      this.broadcastState();
    },
    onScreenSubscriptionChanged: () => this.refreshScreenSubscription(),
    forceLowQuality: () => this.pcScreenStreamer?.setQuality('low'),
    setScreenQuality: (quality) => this.pcScreenStreamer?.setQuality(quality),
    // 外出先の WebRTC P2P（Git 版・Store 版の両方で有効）。P2P を使う間だけ非表示の窓を作る
    createP2pHost: (events) => new P2pWindowHost(events)
  };

  async init(): Promise<void> {
    try {
      this.onBattery = powerMonitor.isOnBatteryPower();
    } catch {
      this.onBattery = false;
    }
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

    this.transfer = new TransferManager(() => this.security.getSettings(), {
      showNotification: (title, body, onClickPath) => {
        if (!presentationQuiet.isQuiet()) defaultShowNotification(title, body, onClickPath);
      }
    });

    this.clipboardSync = new ClipboardSyncManager(
      {
        getSettings: () => this.security.getSettings(),
        isMetered: () => this.getActiveSession()?.isMetered ?? false,
        // PC のクリップボードは接続中の全端末へ送る（端末同士で再転送はしない）
        sendTextToAndroid: (text, hash) => this.sendClipboardTextToAllDevices(text, hash),
        sendImageToAndroid: (pngBuffer, hash) => this.sendClipboardImageToAllDevices(pngBuffer, hash),
        onHistoryUpdated: () => {
          this.broadcastState();
        }
      },
      {
        getPollIntervalMs: () => {
          let idleTimeSec = 0;
          try {
            idleTimeSec = powerMonitor.getSystemIdleTime();
          } catch {
            idleTimeSec = 0;
          }
          return resolveClipboardPollIntervalMs({
            baseIntervalMs: 500,
            onBattery: this.onBattery,
            idleTimeSec
          });
        }
      }
    );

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

    // ADB でつながっている間だけ、スマホでコピーした文字をすぐ PC に入れる（β版機能。Store 版では作らない）
    // scrcpy が未導入の間はキャッシュ判定だけで即 return し、adb.exe 起動を抑える
    if (this.features.betaFeatures) {
      this.phoneClipboardWatcher = new PhoneClipboardWatcher({
        isEnabled: () => this.security.getSettings().clipboardSyncEnabled,
        resolveTarget: async () => {
          const executablePath = await this.scrcpyManager.resolveExecutablePath();
          if (!executablePath) return null;
          const status = await this.scrcpyManager.getStatus();
          const serial = this.scrcpyManager.getPreferredAdbSerial(status, this.getActiveAdbHints());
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
    }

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
      (deviceId) => this.sessionFor(deviceId)?.client ?? null,
      {
        onStatusChanged: () => {
          this.broadcastState();
        }
      },
      // スマホと WS 接続中はノック間隔を 60 秒、バッテリー駆動時はさらに抑える（端末ごとに判定）
      {
        isWsConnected: (deviceId) => this.sessionFor(deviceId)?.wsConnected ?? false,
        isOnBattery: () => this.onBattery
      }
    );

    this.server = new LinkFlowServer({
      port: PC_SERVER_PORT,
      security: this.security,
      transfer: this.transfer,
      pcScreenStreamer: this.pcScreenStreamer,
      callbacks: {
        onPaired: (device) => {
          // ペアリングできたので、中継の待機は不要。ただし成功の返事が中継を通ってスマホへ戻るまでは待つ
          this.pairingRelay.stopSoon();
          this.syncSessionsFromPaired();
          this.syncRelayConnection();
          void this.discovery.knockDevice(device.deviceId, this.server.listeningPort);
          this.updateTrayTooltip();
          this.rebuildTrayMenu?.();
          this.broadcastState();
          notifySimple('LinkFlow', `${device.deviceName} とペアリングしました`);
        },
        onFileReceived: ({ transferId, fileName, kind, size, scanRequestId, result, deviceId }) => {
          this.touchSession(deviceId);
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
            deviceName: this.deviceNameOf(deviceId),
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
        onOpenUrl: (url, deviceId) => {
          void shell.openExternal(url);
          this.pushHistory({
            id: crypto.randomUUID(),
            direction: 'receive',
            kind: 'url',
            name: url,
            url,
            status: 'success',
            detail: 'ブラウザで開きました',
            deviceName: this.deviceNameOf(deviceId),
            timestamp: Date.now()
          });
        },
        onWsConnected: (_remoteIp, deviceId) => {
          const session = this.sessionFor(deviceId);
          if (!session) return;
          session.markWsConnected();
          // 直結 WS が張られたら即座に中継を切断して無料枠を節約する
          session.syncRelay();
          this.syncClipboardPolling();
          this.broadcastState();
        },
        onWsDisconnected: (deviceId) => {
          const session = this.sessionFor(deviceId);
          if (!session) return;
          session.markWsDisconnected();
          session.syncRelay();
          this.syncClipboardPolling();
          this.broadcastState();
          // 切断後の復旧を早めるため、その端末だけ即ノックして間隔を 15 秒に戻す
          this.discovery.kick(session.deviceId);
        },
        onWsHello: (msg, remoteIp, deviceId) => {
          const session = this.sessionFor(deviceId);
          if (!session) return;
          session.applyHello(msg, this.server.hasActiveWsClientFor(session.deviceId));
          this.returnToLanIfPossible(session, msg.lanIps, remoteIp);
          this.broadcastState();
        },
        onWsNetworkStatus: (msg, remoteIp, deviceId) => {
          const session = this.sessionFor(deviceId);
          if (!session) return;
          this.returnToLanIfPossible(session, msg.lanIps, remoteIp);
          if (session.applyNetworkStatus(msg)) {
            this.broadcastState();
          }
        },
        onWsPhotoAdded: (item, deviceId) => {
          this.touchSession(deviceId);
          // 写真トレイは操作系なので、アクティブ端末の新着だけ反映する
          if (deviceId === this.security.getActiveDeviceId()) {
            this.broadcastPhotoAdded(item);
          }
        },
        onClipboardText: ({ text, hash, origin, deviceId }) => {
          this.touchSession(deviceId);
          // スマホ → PC への反映だけ。他の端末へは転送しない（ループ防止）
          const res = this.clipboardSync.applyRemoteText(text, hash, origin);
          if (res.applied) {
            this.broadcastState();
          }
        },
        onClipboardImage: ({ pngBuffer, hash, origin, deviceId }) => {
          this.touchSession(deviceId);
          const res = this.clipboardSync.applyRemoteImage(pngBuffer, hash, origin);
          if (res.applied) {
            this.broadcastState();
          }
        },
        onNotificationPosted: (msg, deviceId) => {
          this.touchSession(deviceId);
          this.notificationMirror.handlePosted(msg, deviceId, this.deviceNameOf(deviceId));
          this.broadcastState();
        },
        onNotificationRemoved: (msg, deviceId) => {
          this.touchSession(deviceId);
          if (this.notificationMirror.handleRemoved(msg, deviceId)) {
            this.broadcastState();
          }
        },
        onDeviceStatus: (msg, deviceId) => {
          const session = this.sessionFor(deviceId);
          if (!session) return;
          if (session.applyDeviceStatus(msg)) {
            this.updateTrayTooltip();
            this.broadcastState();
          }
        },
        onPresentationState: (active, deviceId) => {
          this.touchSession(deviceId);
          presentationQuiet.update(deviceId, active);
        },
        onRemoteInput: async (cmd, deviceId) => {
          this.touchSession(deviceId);
          // 発表モードのレーザーは重ね窓で描く（本物のカーソルは動かさず、PowerShell ワーカーにも流さない）
          if (cmd.action === 'laser_start' || cmd.action === 'laser_move' || cmd.action === 'laser_stop') {
            this.laserPointer?.handle(cmd);
            return;
          }
          await this.remoteControl.execute(cmd);
        },
        onPhoneScreenState: (msg, deviceId) => {
          const session = this.sessionFor(deviceId);
          if (!session) return;
          session.lastSeenAt = Date.now();
          session.phoneScreenState = {
            active: msg.active,
            width: msg.width,
            height: msg.height,
            reason: msg.reason
          };
          this.broadcastState();
        },
        onPcScreenFrame: (packedFrame) => {
          // 中継の端末へだけ流す（各端末で最大 4fps に制限して無料枠を節約する）
          const now = Date.now();
          for (const session of this.sessions.values()) {
            session.forwardPcScreenFrame(packedFrame, now);
          }
        }
      }
    });

    this.syncSessionsFromPaired();
    await this.server.start();
    this.syncRelayConnection();

    const settings = this.security.getSettings();
    this.applyOpenAtLogin(settings.openAtLogin);
    this.syncGlobalHotkeys(settings);

    this.laserPointer = new LaserPointerWindowManager({
      preloadPath: this.preloadPath,
      devServerUrl: this.devServerUrl,
      distHtmlPath: this.distHtmlPath
    });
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

    this.syncClipboardPolling();
    void this.discovery.start(this.server.listeningPort);
    this.phoneClipboardWatcher?.start();
    this.updates.start();

    powerMonitor.on('suspend', this.onSystemSuspend);
    powerMonitor.on('resume', this.onSystemResume);
    powerMonitor.on('lock-screen', this.onScreenLock);
    powerMonitor.on('unlock-screen', this.onScreenUnlock);
    powerMonitor.on('on-battery', this.onPowerBattery);
    powerMonitor.on('on-ac', this.onPowerAc);

    // β版機能（ADB・scrcpy・シームレスカーソル）は Store 版では確認も起動もしない
    if (this.features.betaFeatures) {
      void this.scrcpyManager.refreshStatus().then((scrcpyStatus) => {
        if (settings.seamlessCursorEnabled && scrcpyStatus.adbDevices.length > 0 && !scrcpyStatus.running) {
          void this.tryAutoStartSeamlessStandby();
        }
        this.broadcastState();
      });
    }
  }

  private readonly onSystemSuspend = (): void => {
    this.systemSuspended = true;
    for (const session of this.sessions.values()) {
      session.stopRelay('idle');
    }
    this.syncClipboardPolling();
    this.discovery?.pause();
    void this.phoneClipboardWatcher?.stop();
  };

  private readonly onSystemResume = (): void => {
    this.systemSuspended = false;
    this.syncRelayConnection();
    this.syncClipboardPolling();
    if (!this.screenLocked) {
      this.discovery?.resume();
      this.phoneClipboardWatcher?.start();
    }
    this.broadcastState();
  };

  private readonly onScreenLock = (): void => {
    this.screenLocked = true;
    this.syncClipboardPolling();
    this.discovery?.pause();
    void this.phoneClipboardWatcher?.stop();
  };

  private readonly onScreenUnlock = (): void => {
    this.screenLocked = false;
    this.syncClipboardPolling();
    if (!this.systemSuspended) {
      this.discovery?.resume();
      this.phoneClipboardWatcher?.start();
    }
  };

  private readonly onPowerBattery = (): void => {
    this.onBattery = true;
    this.clipboardSync?.refreshSchedule();
  };

  private readonly onPowerAc = (): void => {
    this.onBattery = false;
    this.clipboardSync?.refreshSchedule();
  };

  shutdown(): void {
    this.updates.stop();
    powerMonitor.off('suspend', this.onSystemSuspend);
    powerMonitor.off('resume', this.onSystemResume);
    powerMonitor.off('lock-screen', this.onScreenLock);
    powerMonitor.off('unlock-screen', this.onScreenUnlock);
    powerMonitor.off('on-battery', this.onPowerBattery);
    powerMonitor.off('on-ac', this.onPowerAc);
    globalShortcut.unregisterAll();
    for (const session of this.sessions.values()) {
      session.destroy();
    }
    this.sessions.clear();
    this.seamlessCursor?.destroy();
    this.clipboardSync?.stop();
    void this.phoneClipboardWatcher?.stop();
    this.pcScreenStreamer?.stop();
    this.scrcpyManager?.shutdown();
    void this.remoteControl?.shutdown();
    this.discovery?.stop();
    this.pairingRelay.stop();
    void this.server?.stop();
    this.edgeDrop?.destroy();
    this.laserPointer?.destroy();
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

  // ---- 複数端末（端末ごとのセッション）----

  /** アクティブ端末（操作系の対象）のセッション */
  private getActiveSession(): DeviceSession | null {
    const id = this.security.getActiveDeviceId();
    return id ? (this.sessions.get(id) ?? null) : null;
  }

  /** deviceId のセッション。省略（不明）のときはアクティブ端末 */
  private sessionFor(deviceId?: string | null): DeviceSession | null {
    if (deviceId) return this.sessions.get(deviceId) ?? null;
    return this.getActiveSession();
  }

  /** 中継・P2P の端末が今の IP を伝えてきて、同じ LAN にいるなら、直結へ戻すためにすぐ呼びかける */
  private returnToLanIfPossible(session: DeviceSession, lanIps: unknown, remoteIp: string | null): void {
    if (remoteIp !== RELAY_VIRTUAL_HOST) return;
    this.discovery.applyReportedLanIps(session.deviceId, lanIps);
  }

  /** 端末から何か届いたときに、最終受信時刻を更新する */
  private touchSession(deviceId?: string | null): void {
    const session = this.sessionFor(deviceId);
    if (session) session.lastSeenAt = Date.now();
  }

  private deviceNameOf(deviceId?: string | null): string | undefined {
    return this.sessionFor(deviceId)?.deviceName;
  }

  /** アクティブ端末の ADB の手がかり（複数の実機があるときの選択に使う） */
  private getActiveAdbHints(): { adbSerial?: string | null; lastLanIp?: string | null } {
    const paired = this.security.getPairedDevice();
    return { adbSerial: paired?.adbSerial ?? null, lastLanIp: paired?.lastLanIp ?? null };
  }

  /**
   * ペアリング済みの端末一覧に、端末ごとのセッションを合わせる（追加・更新・削除）。
   * 端末が増減したときや、ペアリング情報が変わったときに呼ぶ。
   */
  private syncSessionsFromPaired(): void {
    const paired = this.security.getPairedDevices();
    const ids = new Set(paired.map((d) => d.deviceId));

    for (const [deviceId, session] of [...this.sessions]) {
      if (ids.has(deviceId)) continue;
      this.server?.setRelaySender(deviceId, null);
      session.destroy();
      this.sessions.delete(deviceId);
      this.discovery?.forgetDevice(deviceId);
      this.notificationMirror?.clearDevice(deviceId);
    }

    for (const info of paired) {
      const existing = this.sessions.get(info.deviceId);
      if (existing) {
        existing.updateFromPaired(info);
        continue;
      }
      const session = new DeviceSession(info, this.sessionHooks, {
        getSettings: () => this.security.getSettings(),
        notify: (title, body) => notifySimple(title, body)
      });
      this.sessions.set(info.deviceId, session);
      // 直結 WebSocket が無い間は、この端末の中継経路でメッセージを送る
      this.server?.setRelaySender(info.deviceId, (rawText) => session.sendRelayWs(rawText));
    }

    this.refreshScreenSubscription();
    this.scrcpyManager?.setAdbHints(this.getActiveAdbHints());
  }

  /** どの端末かが中継経由で PC 画面を見ているときだけ、画面キャプチャの購読者に数える */
  private refreshScreenSubscription(): void {
    const any = [...this.sessions.values()].some((session) => session.relayScreenSubscribed);
    this.server?.setExternalPcScreenSubscriber(any);
  }

  private isAnyTransportConnected(): boolean {
    for (const session of this.sessions.values()) {
      if (session.isConnected()) return true;
    }
    return false;
  }

  /** 全端末の中継接続を、それぞれの状態に合わせて管理する */
  private syncRelayConnection(): void {
    for (const session of this.sessions.values()) {
      session.syncRelay();
    }
  }

  /** アクティブ端末が切り替わった・解除されたときの後始末 */
  private async onActiveDeviceChanged(reason: string): Promise<void> {
    this.scrcpyManager?.setAdbHints(this.getActiveAdbHints());
    if (this.features.betaFeatures) {
      // ADB の対象端末が変わるので、シームレスカーソルの待機は止める
      await this.seamlessCursor.stopStandby(reason);
      void this.phoneClipboardWatcher?.check();
    }
    this.updateTrayTooltip();
    this.rebuildTrayMenu?.();
    this.syncClipboardPolling();
    this.broadcastState();
  }

  /** PC のクリップボード（文字）を接続中の全端末へ送る。1 台でも届けば true */
  private async sendClipboardTextToAllDevices(text: string, hash: string): Promise<boolean> {
    let anySent = false;
    await Promise.all(
      [...this.sessions.values()].map(async (session) => {
        if (this.server.sendWsClipboardText(text, hash, session.deviceId)) {
          anySent = true;
          return;
        }
        const targetHost = session.resolveTargetHost(this.discovery);
        if (session.client && targetHost) {
          try {
            await session.client.pushClipboardText(targetHost, session.androidPort, text, hash);
            anySent = true;
          } catch {
            // この端末へは届かなかった（他の端末への送信は続ける）
          }
        }
      })
    );
    return anySent;
  }

  /** PC のクリップボード（画像）を接続中の全端末へ送る。1 台でも届けば true */
  private async sendClipboardImageToAllDevices(pngBuffer: Buffer, hash: string): Promise<boolean> {
    let anySent = false;
    await Promise.all(
      [...this.sessions.values()].map(async (session) => {
        const targetHost = session.resolveTargetHost(this.discovery);
        if (session.client && targetHost) {
          try {
            await session.client.pushClipboardImage(targetHost, session.androidPort, pngBuffer, hash);
            anySent = true;
          } catch {
            // この端末へは届かなかった（他の端末への送信は続ける）
          }
        }
      })
    );
    return anySent;
  }

  private syncClipboardPolling(): void {
    const enabled = this.security.getSettings().clipboardSyncEnabled;
    if (
      shouldRunClipboardPolling({
        clipboardSyncEnabled: enabled,
        isConnected: this.isAnyTransportConnected(),
        isSuspended: this.systemSuspended,
        isScreenLocked: this.screenLocked
      })
    ) {
      this.clipboardSync.start();
    } else {
      this.clipboardSync.stop();
    }
  }

  private getSnapshot(): LinkFlowStateSnapshot {
    const identity = this.security.getOrCreateIdentity();
    const pairedList = this.security.getPairedDevices();
    const activeId = this.security.getActiveDeviceId();
    const paired = this.security.getPairedDevice();
    const active = activeId ? (this.sessions.get(activeId) ?? null) : null;
    const settings = this.security.getSettings();
    const net = this.discovery.getNetworkSnapshot(activeId ?? undefined);

    // 既存の画面・IPC との後方互換のため、connection などはアクティブ端末の値を投影する
    const connection: ConnectionState = active
      ? active.getConnectionState(net)
      : {
          wsConnected: false,
          transport: net.resolvedTransport,
          isMetered: false,
          androidReachable: net.androidReachable,
          activeHost: net.activeHost,
          lastKnockAt: net.lastKnockAt,
          lastSeenAt: null,
          pcHosts: net.pcHosts,
          tetheringGatewayIp: net.tetheringGatewayIp,
          relayState: settings.relayEnabled ? 'idle' : 'disabled',
          relayError: null
        };

    const cursorStatus = this.seamlessCursor.getStatus();
    const scrcpyCached = this.scrcpyManager.getCachedStatus();
    const effectiveScrcpyStatus = {
      ...scrcpyCached,
      cursorRunning: cursorStatus.standby || cursorStatus.active
    };

    const devices = pairedList.flatMap((info) => {
      const session = this.sessions.get(info.deviceId);
      if (!session) return [];
      return [
        session.toSummary(
          info,
          info.deviceId === activeId,
          this.discovery.getNetworkSnapshot(info.deviceId)
        )
      ];
    });

    return {
      pcId: identity.pcId,
      pcName: identity.pcName,
      certFingerprint: identity.certFingerprint,
      edition: this.edition,
      pairedDevice: toPublicPairedDevice(paired),
      devices,
      activeDeviceId: activeId,
      maxPairedDevices: MAX_PAIRED_DEVICES,
      connection,
      settings,
      history: [...this.history],
      deviceStatus: active?.lowBattery.getStatus() ?? null,
      notifications: this.notificationMirror.getNotifications(),
      clipboardHistory: this.clipboardSync.getHistory(),
      phoneClipboardLive: this.phoneClipboardWatcher?.isActive() ?? false,
      findPhoneActive: active?.findPhoneActive ?? false,
      phoneScreenState: { ...(active?.phoneScreenState ?? { active: false, width: 0, height: 0, reason: null }) },
      scrcpyStatus: effectiveScrcpyStatus,
      seamlessCursor: cursorStatus,
      pendingScanRequestId: this.pendingScanRequestId,
      latestScanResult: this.latestScanResult ? { ...this.latestScanResult } : null,
      update: this.updates.getState()
    };
  }

  private lastUpdatePhase: UpdatePhase | null = null;

  private onUpdateChanged(): void {
    this.broadcastState();
    // メニューは「再起動して更新」が出る・消えるときだけ作り直す
    const { phase } = this.updates.getState();
    if (phase !== this.lastUpdatePhase) {
      this.lastUpdatePhase = phase;
      this.rebuildTrayMenu?.();
    }
  }

  private updateTrayTooltip(): void {
    if (!this.tray) return;
    const paired = this.security.getPairedDevice();
    const active = this.getActiveSession();
    this.tray.setToolTip(formatTrayTooltip(paired?.deviceName, active?.lowBattery.getStatus() ?? null));
  }

  private performTogglePrivacyMode(): AppSettings {
    const current = this.security.getSettings();
    const updated = this.security.updateSettings({ privacyMode: !current.privacyMode });
    this.rebuildTrayMenu?.();
    this.broadcastState();
    return updated;
  }

  /** 「スマホを鳴らして探す」。操作系なのでアクティブ端末が対象 */
  private async performToggleFindPhone(action?: FindPhoneAction): Promise<boolean> {
    const session = this.getActiveSession();
    if (!session) {
      throw new Error('Android 端末に接続できていないため、スマホの鳴動を切り替えられません');
    }
    const nextAction: FindPhoneAction = action ?? (session.findPhoneActive ? 'stop' : 'start');
    const delivered = this.server.sendWsFindPhone(nextAction, session.deviceId);

    if (!delivered) {
      const targetHost = session.resolveTargetHost(this.discovery);
      if (session.client && targetHost) {
        const res = await session.client.findPhone(targetHost, session.androidPort, nextAction);
        session.findPhoneActive = res.active;
        this.rebuildTrayMenu?.();
        this.broadcastState();
        return session.findPhoneActive;
      }
      throw new Error('Android 端末に接続できていないため、スマホの鳴動を切り替えられません');
    }

    session.findPhoneActive = nextAction === 'start';
    this.rebuildTrayMenu?.();
    this.broadcastState();
    return session.findPhoneActive;
  }

  /**
   * 通知への返信。通知は (deviceId, key) で区別し、通知を送ってきた端末へ返す。
   * deviceId を省略したときは、キーが一致する通知の端末（無ければアクティブ端末）へ返す。
   */
  private async performReplyNotification(
    key: string,
    text: string,
    deviceId?: string
  ): Promise<boolean> {
    const trimmed = text.trim();
    if (!key || !trimmed) return false;

    const ownerId =
      deviceId ??
      this.notificationMirror.getNotifications().find((item) => item.key === key)?.deviceId;
    const session = this.sessionFor(ownerId);
    if (!session) {
      throw new Error('Android 端末に接続できていません');
    }

    if (this.server.sendWsNotificationReply(key, trimmed, session.deviceId)) {
      return true;
    }

    const targetHost = session.resolveTargetHost(this.discovery);
    if (!session.client || !targetHost) {
      throw new Error('Android 端末に接続できていません');
    }
    const res = await session.client.replyNotification(targetHost, session.androidPort, key, trimmed);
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
      app.setLoginItemSettings(
        buildLoginItemSettings({
          openAtLogin: enabled,
          execPath: process.execPath,
          appRootDir: this.appRootDir,
          isPackaged: isPackagedLayout(process.execPath, this.appRootDir)
        })
      );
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

    if (this.features.betaFeatures && settings.seamlessCursorEnabled && settings.seamlessCursorHotkey.trim()) {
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

    const serial = this.scrcpyManager.getPreferredAdbSerial(status, this.getActiveAdbHints());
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

    const session = this.getActiveSession();
    if (!session) {
      throw new Error('Android 端末に接続できていません');
    }

    const requestId = crypto.randomUUID();
    this.pendingScanRequestId = requestId;
    this.pendingScanMode = mode;
    this.broadcastState();

    if (this.server.sendWsCameraScanRequest(requestId, mode, session.deviceId)) {
      return { ok: true, requestId, via: 'ws' };
    }

    const targetHost = session.resolveTargetHost(this.discovery);
    if (session.client && targetHost) {
      try {
        const res = await session.client.requestCameraScan(
          targetHost,
          session.androidPort,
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
    const session = this.getActiveSession();
    const targetHost = session?.resolveTargetHost(this.discovery) ?? null;
    if (!session || !session.client || !targetHost) {
      const errRec: TransferRecord = {
        id: crypto.randomUUID(),
        direction: 'send',
        kind,
        name: fileName,
        size: buffer.length,
        status: 'error',
        detail: 'Android 端末に接続できていません',
        deviceName: session?.deviceName,
        timestamp: Date.now()
      };
      this.pushHistory(errRec);
      notifySimple('LinkFlow 送信失敗', errRec.detail ?? '');
      return errRec;
    }

    try {
      const res = await session.client.uploadFile(targetHost, session.androidPort, {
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
        deviceName: session.deviceName,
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
        deviceName: session.deviceName,
        timestamp: Date.now()
      };
      this.pushHistory(errRec);
      notifySimple('LinkFlow 送信エラー', message);
      return errRec;
    }
  }

  private async resolvePhotoTrayItem(
    session: DeviceSession,
    targetHost: string,
    item: PhotoItem
  ): Promise<PhotoTrayItem> {
    // MediaStore の _ID は端末内で安定（端末をまたぐと重なるので deviceId でも分ける）。編集で内容が変わった場合に備えサイズも鍵に含める
    const cacheKey = `${session.deviceId}:${item.id}:${item.size}`;
    const cached = this.thumbCache.get(cacheKey);
    if (cached) return { ...item, thumbDataUrl: cached };
    if (!session.client) return { ...item };
    try {
      const thumb = await session.client.fetchPhotoThumb(targetHost, session.androidPort, item.id);
      const thumbDataUrl = `data:${thumb.contentType};base64,${thumb.buffer.toString('base64')}`;
      this.thumbCache.set(cacheKey, thumbDataUrl);
      return { ...item, thumbDataUrl };
    } catch {
      return { ...item };
    }
  }

  private async performSendFiles(filePaths: string[]): Promise<TransferRecord[]> {
    const results: TransferRecord[] = [];
    const settings = this.security.getSettings();
    const session = this.getActiveSession();
    const targetHost = session?.resolveTargetHost(this.discovery) ?? null;
    const deviceName = session?.deviceName;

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
            // ADB でのサイレントインストールはβ版機能（Store 版では常にワイヤレス転送）
            adbSilentInstall: this.features.betaFeatures && settings.adbSilentInstall,
            targetHost,
            targetPort: session?.androidPort ?? 51821,
            client: session?.client ?? null,
            adbHints: this.getActiveAdbHints()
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
            deviceName,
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
            deviceName,
            timestamp: Date.now()
          };
          this.pushHistory(rec);
          results.push(rec);
        }
        continue;
      }

      if (!session || !session.client || !targetHost) {
        const rec: TransferRecord = {
          id: crypto.randomUUID(),
          direction: 'send',
          kind,
          name: fileName,
          size: stat.size,
          status: 'error',
          detail: 'Android 端末への接続先が見つかりません',
          deviceName,
          timestamp: Date.now()
        };
        this.pushHistory(rec);
        results.push(rec);
        continue;
      }

      try {
        const uploadRes = await session.client.uploadFile(targetHost, session.androidPort, {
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
          deviceName,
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
          deviceName,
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

    const session = this.getActiveSession();
    const targetHost = session?.resolveTargetHost(this.discovery) ?? null;

    if (session && session.client && targetHost) {
      try {
        await session.client.openUrl(targetHost, session.androidPort, trimmed);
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
          deviceName: session.deviceName,
          timestamp: Date.now()
        };
        this.pushHistory(rec);
        return rec;
      } catch {
        // WS フォールバックを試行
      }
    }

    if (session && this.server.sendWsOpenUrl(trimmed, session.deviceId)) {
      const rec: TransferRecord = {
        id: crypto.randomUUID(),
        direction: 'send',
        kind: 'url',
        name: trimmed,
        url: trimmed,
        status: 'success',
        detail: 'WebSocket でスマホへ送信しました',
        deviceName: session.deviceName,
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
      deviceName: session?.deviceName,
      timestamp: Date.now()
    };
    this.pushHistory(rec);
    return rec;
  }

  private async ensureCachedFullPhoto(photo: PhotoItem): Promise<string> {
    const session = this.getActiveSession();
    const safeName = sanitizeFileName(photo.name || `${photo.id}.jpg`);
    // 端末をまたいで写真 ID が重なってもぶつからないよう、deviceId でキャッシュを分ける
    const cachedPath = path.join(
      this.photoCacheDir,
      `${sanitizeFileName(session?.deviceId ?? 'unknown')}_${sanitizeFileName(photo.id)}_${safeName}`
    );
    if (fs.existsSync(cachedPath)) {
      return cachedPath;
    }

    const targetHost = session?.resolveTargetHost(this.discovery) ?? null;
    if (!session || !session.client || !targetHost) {
      throw new Error('スマホに接続できていません');
    }

    const { buffer } = await session.client.fetchPhotoFull(targetHost, session.androidPort, photo.id);
    fs.writeFileSync(cachedPath, buffer);
    return cachedPath;
  }

  private registerIpcHandlers(): void {
    ipcMain.handle('linkflow:get-state', () => this.getSnapshot());

    ipcMain.handle('linkflow:generate-pairing', async (): Promise<PairingDisplayInfo> => {
      // 追加ペアリング用の QR。既に最大台数なら、新しい端末は登録できないので案内して止める
      if (this.security.getPairedDevices().length >= MAX_PAIRED_DEVICES) {
        throw new PairedDeviceLimitError();
      }
      const identity = this.security.getOrCreateIdentity();
      const { pcHosts } = this.discovery.refreshLocalHosts();
      const { token, expiresAt } = this.security.issuePairToken();
      const settings = this.security.getSettings();
      const trimmedRelayUrl = settings.relayUrl.trim();

      const relayPair = canUsePairingRelay(settings);
      const payload: PairingQrPayload = {
        v: PROTOCOL_VERSION,
        pcId: identity.pcId,
        pcName: identity.pcName,
        hosts: pcHosts.length > 0 ? pcHosts : ['127.0.0.1'],
        port: this.server.listeningPort,
        pairToken: token,
        certFingerprint: identity.certFingerprint,
        ...(trimmedRelayUrl && isValidHttpUrl(trimmedRelayUrl) ? { relayUrl: trimmedRelayUrl } : {}),
        ...(relayPair ? { relayPair: true, pairProof: PAIR_PROOF_VERSION } : {})
      };

      if (relayPair) {
        this.pairingRelay.start({
          relayUrl: trimmedRelayUrl,
          pairToken: token,
          expiresAt,
          localPcPort: () => this.server.listeningPort,
          pcCertFingerprint: () => identity.certFingerprint
        });
      } else {
        this.pairingRelay.stop();
      }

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

    // deviceId を省略するとアクティブ端末を解除する。他の端末のペアリングはそのまま
    ipcMain.handle('linkflow:unpair-device', async (_event, deviceId?: string) => {
      const targetId = deviceId ?? this.security.getActiveDeviceId();
      if (!targetId || !this.security.getPairedDeviceById(targetId)) {
        return this.getSnapshot();
      }
      const wasActive = targetId === this.security.getActiveDeviceId();
      if (wasActive && this.features.betaFeatures) {
        await this.seamlessCursor.stopStandby('unpaired');
      }
      this.security.removePairedDevice(targetId);
      this.server.disconnectDevice(targetId);
      presentationQuiet.update(targetId, false);
      this.syncSessionsFromPaired();
      this.thumbCache.clear();
      if (this.security.getPairedDevices().length === 0) {
        this.pendingScanRequestId = null;
        this.pendingScanMode = undefined;
        this.latestScanResult = null;
      }
      await this.onActiveDeviceChanged('unpaired');
      return this.getSnapshot();
    });

    // 操作系（送信・写真・スマホを鳴らす・ADB 等）の対象端末を切り替える
    ipcMain.handle('linkflow:select-device', async (_event, deviceId: string) => {
      if (deviceId !== this.security.getActiveDeviceId() && this.security.setActiveDevice(deviceId)) {
        this.thumbCache.clear();
        await this.onActiveDeviceChanged('device_switched');
        void this.discovery.knockDevice(deviceId, this.server.listeningPort);
      }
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
      if (partial.clipboardSyncEnabled !== undefined) {
        const wasRunning = this.clipboardSync.isRunning();
        this.syncClipboardPolling();
        if (partial.clipboardSyncEnabled === true && wasRunning) {
          this.clipboardSync.captureBaseline();
        }
      }
      if (partial.clipboardSyncEnabled !== undefined || partial.scrcpyPath !== undefined) {
        void this.phoneClipboardWatcher?.check();
      }
      if (
        this.features.betaFeatures &&
        (partial.seamlessCursorEnabled !== undefined ||
          partial.seamlessCursorTriggerMode !== undefined ||
          partial.seamlessCursorSide !== undefined ||
          partial.seamlessCursorHotkey !== undefined ||
          partial.seamlessCursorBackend !== undefined)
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
      if (this.features.betaFeatures && partial.scrcpyPath !== undefined) {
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
      const session = this.getActiveSession();
      const targetHost = session?.resolveTargetHost(this.discovery) ?? null;
      if (!session || !session.client || !targetHost) {
        throw new Error('Android 端末に接続できていません');
      }

      const recent = await session.client.fetchRecentPhotos(targetHost, session.androidPort, limit);
      const prevMetered = session.isMetered;
      session.isMetered = recent.isMetered;

      // 取得済みはキャッシュから返し、未取得分だけ最大 4 並列で取りに行く
      const items: PhotoTrayItem[] = await mapWithConcurrency(
        recent.items,
        PHOTO_THUMB_CONCURRENCY,
        (item) => this.resolvePhotoTrayItem(session, targetHost, item)
      );

      // 状態に載る isMetered が変わったときだけ配信する
      if (prevMetered !== session.isMetered) {
        this.broadcastState();
      }
      return {
        isMetered: recent.isMetered,
        items
      };
    });

    ipcMain.handle('linkflow:fetch-photo-thumb', async (_event, photo: PhotoItem) => {
      const session = this.getActiveSession();
      const targetHost = session?.resolveTargetHost(this.discovery) ?? null;
      if (!session || !session.client || !targetHost) {
        throw new Error('Android 端末に接続できていません');
      }
      return this.resolvePhotoTrayItem(session, targetHost, photo);
    });

    ipcMain.handle('linkflow:fetch-photo-full-and-copy', async (_event, photo: PhotoItem) => {
      const session = this.getActiveSession();
      // 端末が違えば写真 ID が重なることがあるので、端末ごとに進行中のダウンロードを区別する
      const downloadKey = `${session?.deviceId ?? ''}:${photo.id}`;
      const existing = this.inFlightPhotoDownloads.get(downloadKey);
      if (existing) {
        return existing;
      }

      const task = (async (): Promise<{ savedPath: string; copied: boolean }> => {
        const targetHost = session?.resolveTargetHost(this.discovery) ?? null;
        if (!session || !session.client || !targetHost) {
          throw new Error('Android 端末に接続できていません');
        }

        const { buffer } = await session.client.fetchPhotoFull(targetHost, session.androidPort, photo.id);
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
          deviceName: session.deviceName,
          timestamp: Date.now()
        });

        return { savedPath: saved.savedPath, copied };
      })();

      this.inFlightPhotoDownloads.set(downloadKey, task);
      try {
        return await task;
      } finally {
        this.inFlightPhotoDownloads.delete(downloadKey);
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

    // 受信したファイルそのものを開く（履歴・最新スキャンに載っているパスだけ。任意のパスは実行しない）
    ipcMain.handle('linkflow:open-received-file', async (_event, targetPath: string) => {
      if (!targetPath || !fs.existsSync(targetPath)) return false;
      const known =
        this.history.some((r) => r.direction === 'receive' && r.savedPath === targetPath) ||
        this.latestScanResult?.savedPath === targetPath;
      if (!known) return false;
      // スマホから届いた実行できる形式は、開くと動いてしまうので、フォルダで場所を示すだけにする
      if (isRunnableFile(targetPath)) {
        shell.showItemInFolder(targetPath);
        return true;
      }
      return (await shell.openPath(targetPath)) === '';
    });

    // 受信したファイルの保存先フォルダを開く
    ipcMain.handle('linkflow:open-downloads-folder', async () => {
      const dir = this.security.getSettings().downloadsDir;
      fs.mkdirSync(dir, { recursive: true });
      return (await shell.openPath(dir)) === '';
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

    ipcMain.handle(
      'linkflow:reply-notification',
      (_event, key: string, text: string, deviceId?: string) =>
        this.performReplyNotification(key, text, deviceId)
    );

    ipcMain.handle('linkflow:dismiss-notification', (_event, key: string, deviceId?: string) => {
      if (this.notificationMirror.dismiss(key, deviceId)) {
        this.broadcastState();
      }
    });

    ipcMain.handle('linkflow:toggle-find-phone', (_event, action?: FindPhoneAction) =>
      this.performToggleFindPhone(action)
    );

    ipcMain.handle('linkflow:toggle-privacy-mode', () => this.performTogglePrivacyMode());

    // β版機能（ADB・scrcpy・シームレスカーソル）の IPC は Git 版でだけ登録する
    if (this.features.betaFeatures) {
      this.registerBetaIpcHandlers();
    }

    ipcMain.handle('linkflow:request-camera-scan', (_event, mode: CameraScanMode) =>
      this.performRequestCameraScan(mode)
    );

    ipcMain.handle('linkflow:run-connection-diagnostics', () => {
      const settings = this.security.getSettings();
      const active = this.getActiveSession();
      return runConnectionDiagnostics({
        pairedDevice: this.security.getPairedDevice(),
        relayEnabled: settings.relayEnabled,
        relayUrl: settings.relayUrl,
        relayPeerOnline: active?.relayTunnel?.isConnected() ?? false,
        serverListening: true,
        pcPort: this.server.listeningPort,
        client: active?.client ?? null
      });
    });

    // ご意見を送る: 付ける情報のプレビュー（実際に送る値を画面に見せるため）
    ipcMain.handle('linkflow:get-feedback-preview', () => this.buildFeedbackPreview());

    // ご意見を送る: 本文・連絡先はログに出さない
    ipcMain.handle('linkflow:send-feedback', (_event, request: FeedbackSendRequest) => {
      const safeRequest: FeedbackSendRequest = {
        message: typeof request?.message === 'string' ? request.message : '',
        contact: typeof request?.contact === 'string' ? request.contact : undefined,
        includeDeviceInfo: request?.includeDeviceInfo === true,
        includeConnection: request?.includeConnection === true
      };
      // ご意見は開発者あて。自前の中継を設定していても、公式の中継へ送る
      return sendFeedback(DEFAULT_RELAY_URL, safeRequest, this.buildFeedbackPreview());
    });

    ipcMain.handle('linkflow:check-update', () => this.updates.check());
    ipcMain.handle('linkflow:install-update', () => this.updates.install());
  }

  /** ご意見に付ける情報（アプリの版・端末・操作中の端末の接続経路） */
  private buildFeedbackPreview(): FeedbackPreview {
    const conn = this.getSnapshot().connection;
    return {
      deviceInfo: collectDeviceInfo(app.getVersion(), this.edition),
      transport: describeTransportForFeedback(conn.wsConnected, conn.transport)
    };
  }

  /** β版機能（画面ミラー・ワイヤレス ADB・シームレスカーソル）の IPC。Store 版では登録しない */
  private registerBetaIpcHandlers(): void {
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
      void this.phoneClipboardWatcher?.check();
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
        void this.phoneClipboardWatcher?.check();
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

  }

  private createMainWindow(): void {
    const icoPath = resolveWindowIconPath(process.platform, this.appIconIcoPath, (p) =>
      fs.existsSync(p)
    );
    const useIco = icoPath !== null && !nativeImage.createFromPath(icoPath).isEmpty();
    const win = new BrowserWindow({
      width: 980,
      height: 700,
      minWidth: 760,
      minHeight: 540,
      center: true,
      // setAppDetails 適用前に既定アイコンでタスクバーへ出ないよう、ready-to-show まで非表示で構築する
      show: false,
      // 起動時の白/黒のちらつきを防ぐため、OS のテーマに合わせた背景色を先に塗る
      backgroundColor: nativeTheme.shouldUseDarkColors ? '#000000' : '#F5F5F7',
      title: `LinkFlow (${os.hostname()})`,
      icon: useIco ? icoPath : nativeImage.createFromDataURL(APP_ICON_PNG),
      webPreferences: {
        preload: this.preloadPath,
        contextIsolation: true,
        nodeIntegration: false
      }
    });

    const appDetails = buildWindowsAppDetails({
      platform: process.platform,
      icoPath: this.appIconIcoPath,
      icoExists: useIco,
      execPath: process.execPath,
      appRootDir: this.appRootDir,
      isPackaged: isPackagedLayout(process.execPath, this.appRootDir)
    });
    if (appDetails) {
      try {
        win.setAppDetails(appDetails);
      } catch {
        // タスクバー詳細設定に未対応の環境では既定動作のまま続行
      }
    }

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
      const pairedList = this.security.getPairedDevices();
      const activeId = this.security.getActiveDeviceId();
      const active = this.getActiveSession();
      const update = this.updates.getState();
      const template: Electron.MenuItemConstructorOptions[] = [
        {
          label: 'LinkFlow を開く',
          click: () => this.showMainWindow()
        },
        ...(update.phase === 'ready'
          ? [
              {
                label: `再起動して更新（${update.version}）`,
                click: () => {
                  try {
                    this.updates.install();
                  } catch (err) {
                    notifySimple('LinkFlow', err instanceof Error ? err.message : '更新できませんでした');
                  }
                }
              } satisfies Electron.MenuItemConstructorOptions
            ]
          : []),
        // 2 台以上ペアリングしているときだけ、操作の対象端末を切り替えられる
        ...(pairedList.length >= 2
          ? [
              {
                label: '対象端末の切り替え',
                submenu: pairedList.map(
                  (device): Electron.MenuItemConstructorOptions => ({
                    label: device.deviceName,
                    type: 'radio',
                    checked: device.deviceId === activeId,
                    click: () => {
                      if (this.security.setActiveDevice(device.deviceId)) {
                        this.thumbCache.clear();
                        void this.onActiveDeviceChanged('device_switched');
                      }
                    }
                  })
                )
              } satisfies Electron.MenuItemConstructorOptions
            ]
          : []),
        {
          label: 'プライバシーモード切替',
          type: 'checkbox',
          checked: settings.privacyMode,
          click: () => {
            this.performTogglePrivacyMode();
          }
        },
        {
          label: active?.findPhoneActive ? 'スマホの鳴動を止める' : 'スマホを鳴らして探す',
          click: () => {
            void this.performToggleFindPhone().catch((err) => {
              notifySimple(
                'LinkFlow',
                err instanceof Error ? err.message : 'スマホの鳴動操作に失敗しました'
              );
            });
          }
        },
        // シームレスカーソルはβ版機能（Store 版のメニューには出さない）
        ...(this.features.betaFeatures ? [{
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
        } satisfies Electron.MenuItemConstructorOptions] : []),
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
      ];
      tray.setContextMenu(Menu.buildFromTemplate(template));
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

  app.setAppUserModelId(APP_USER_MODEL_ID);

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
