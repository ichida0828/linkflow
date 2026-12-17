import { AndroidHttpsClient, RELAY_VIRTUAL_HOST } from './client';
import type { DiscoveryManager } from './discovery';
import { LowBatteryMonitor, type LowBatteryHooks } from './phase2Features';
import { P2pLink, type P2pHost, type P2pHostEvents } from './p2pLink';
import {
  isValidHttpUrl,
  type DeviceStatusMessage,
  type ScreenQuality,
  type TransportType,
  type WsHelloMessage,
  type WsNetworkStatusMessage
} from './protocol';
import {
  RelayTunnelClient,
  type RelayConnectionState,
  type RelayScreenControlMessage
} from './relayTunnel';
import type {
  AppSettings,
  ConnectionState,
  PairedDeviceInfo,
  PairedDeviceRuntimeSummary,
  PhoneScreenStateSnapshot
} from './types';

/** 端末セッションが、アプリ本体（main.ts）へ依頼・通知するための窓口 */
export interface DeviceSessionHooks {
  getSettings: () => AppSettings;
  getLocalPcPort: () => number;
  getPcCertFingerprint: () => string;
  isSystemSuspended: () => boolean;
  /** その端末が直結 WebSocket でつながっているか */
  hasDirectWs: (deviceId: string) => boolean;
  /** 中継から届いた WebSocket メッセージをサーバーの処理へ渡す */
  dispatchWs: (deviceId: string, rawText: string) => void;
  /** 状態が変わった（クリップボード監視の見直しと画面への配信を行う） */
  onChanged: () => void;
  /** 中継経由の PC 画面配信の購読状態が変わった */
  onScreenSubscriptionChanged: () => void;
  /** 中継時は PC 画面を低画質に固定する */
  forceLowQuality: () => void;
  /** P2P のとき、スマホが選んだ画質を PC 画面の配信へ反映する */
  setScreenQuality?: (quality: ScreenQuality) => void;
  /** WebRTC P2P の実体（非表示ウィンドウ）を作る。無ければ P2P は使わない */
  createP2pHost?: (events: P2pHostEvents) => P2pHost;
}

export type DeviceNetworkSnapshot = ReturnType<DiscoveryManager['getNetworkSnapshot']>;

/** 中継経由の PC 画面フレームの最短送信間隔（4fps） */
const RELAY_SCREEN_FRAME_INTERVAL_MS = 250;

/**
 * ペアリング済みの 1 台（スマホ・タブレット）の接続をまとめて持つ。
 * 直結 WebSocket・中継トンネル・電池監視・状態を端末ごとに独立して管理し、
 * 「直結か中継か」の判断（接続先の解決・接続中の判定）はこのクラスに集めている。
 * WebRTC P2P（外出先の直接接続）も端末ごとに持ち、開いている間は中継の代わりにそちらで送る。
 */
export class DeviceSession {
  readonly deviceId: string;
  deviceName: string;
  androidPort: number;
  private authToken: string;
  private androidCertFingerprint: string;

  client: AndroidHttpsClient | null = null;
  readonly lowBattery: LowBatteryMonitor;

  relayTunnel: RelayTunnelClient | null = null;
  private relayTunnelConfigKey: string | null = null;
  relayState: RelayConnectionState = 'idle';
  relayError: string | null = null;
  relayScreenSubscribed = false;
  private lastRelayScreenFrameAt = 0;
  /** WebRTC P2P（中継のトンネルごとに作り、トンネルを止めたら捨てる） */
  private p2p: P2pLink | null = null;

  wsConnected = false;
  transport: TransportType | null = null;
  isMetered = false;
  lastSeenAt: number | null = null;
  lastDeviceStatusKey: string | null = null;
  lastWsNetworkKey: string | null = null;
  findPhoneActive = false;
  phoneScreenState: PhoneScreenStateSnapshot = { active: false, width: 0, height: 0, reason: null };

  private readonly hooks: DeviceSessionHooks;

  constructor(
    info: PairedDeviceInfo,
    hooks: DeviceSessionHooks,
    lowBatteryHooks: Omit<LowBatteryHooks, 'getDeviceName'>
  ) {
    this.deviceId = info.deviceId;
    this.deviceName = info.deviceName;
    this.androidPort = info.androidPort;
    this.authToken = info.authToken;
    this.androidCertFingerprint = info.androidCertFingerprint;
    this.hooks = hooks;
    this.lowBattery = new LowBatteryMonitor({
      ...lowBatteryHooks,
      getDeviceName: () => this.deviceName
    });
    this.applyCredentials();
  }

  /** ペアリング情報（名前・ポート・トークン）が変わったときに反映する */
  updateFromPaired(info: PairedDeviceInfo): void {
    this.deviceName = info.deviceName;
    this.androidPort = info.androidPort;
    this.authToken = info.authToken;
    this.androidCertFingerprint = info.androidCertFingerprint;
    this.applyCredentials();
  }

  private applyCredentials(): void {
    if (this.client) {
      this.client.updateCredentials(this.androidCertFingerprint, this.authToken);
    } else {
      this.client = new AndroidHttpsClient({
        expectedCertFingerprint: this.androidCertFingerprint,
        authToken: this.authToken
      });
    }
    this.client.setRelayRequester((params) => {
      if (!this.relayTunnel || !this.relayTunnel.isConnected()) {
        return Promise.reject(new Error('クラウド中継経由でスマートフォンに接続されていません。'));
      }
      return this.relayTunnel.sendHttpRequest(params);
    });
  }

  // ---- 経路の判断（直結 / 中継）はここに集める ----

  /** 直結 WebSocket が開いていないとき、中継がつながっていればその経由で話す */
  isViaRelay(): boolean {
    return !this.hooks.hasDirectWs(this.deviceId) && Boolean(this.relayTunnel?.isConnected());
  }

  /** 中継経由で話していて、かつ内部多重化フレームを P2P で送っているか */
  isP2pActive(): boolean {
    return this.isViaRelay() && this.p2p?.isOpen() === true;
  }

  /** 画面に出す経路。P2P で話しているときは 'p2p'、それ以外は端末が報告した値 */
  private effectiveTransport(): TransportType | null {
    return this.isP2pActive() ? 'p2p' : this.transport;
  }

  /** 何らかの経路（直結 WebSocket か中継）でつながっているか */
  isConnected(): boolean {
    return this.wsConnected || this.isViaRelay();
  }

  /**
   * HTTPS の宛先を決める。直結（LAN / テザリング）を最優先し、無ければ中継の仮想ホスト、
   * それも無ければ直結の候補を返す。
   */
  resolveTargetHost(discovery: Pick<DiscoveryManager, 'getNetworkSnapshot' | 'resolveBestTargetHost'>): string | null {
    const net = discovery.getNetworkSnapshot(this.deviceId);
    if (net.activeHost) return net.activeHost;
    if (this.isViaRelay()) return RELAY_VIRTUAL_HOST;
    return discovery.resolveBestTargetHost(this.deviceId);
  }

  /** サーバーが「直結 WebSocket が無い」ときに使う中継の送信口 */
  sendRelayWs(rawText: string): boolean {
    return this.relayTunnel?.sendWsJson(rawText) ?? false;
  }

  // ---- 状態の更新 ----

  markWsConnected(): void {
    this.wsConnected = true;
    this.lastSeenAt = Date.now();
    // 同じ Wi-Fi・テザリングで直結できたので、P2P も閉じる（中継と同じ扱い）
    this.p2p?.closeForDirect();
    // 直結 WS が張られたら即座に中継を切断して無料枠を節約する
    this.setRelayScreenSubscribed(false);
  }

  markWsDisconnected(): void {
    this.wsConnected = false;
    this.transport = null;
    this.lastWsNetworkKey = null;
    this.phoneScreenState = { ...this.phoneScreenState, active: false };
  }

  applyHello(msg: WsHelloMessage, hasDirectWs: boolean): void {
    if (hasDirectWs) this.wsConnected = true;
    this.transport = msg.transport;
    this.isMetered = msg.isMetered;
    this.lastWsNetworkKey = `${msg.transport}|${msg.isMetered ? 1 : 0}`;
    this.lastSeenAt = Date.now();
  }

  /** 戻り値: 表示に関わる値が変わったか */
  applyNetworkStatus(msg: WsNetworkStatusMessage): boolean {
    const nextKey = `${msg.transport}|${msg.isMetered ? 1 : 0}`;
    const changed = this.lastWsNetworkKey !== nextKey;
    this.lastWsNetworkKey = nextKey;
    this.transport = msg.transport;
    this.isMetered = msg.isMetered;
    this.lastSeenAt = Date.now();
    return changed;
  }

  /** 戻り値: 表示に関わる値が変わったか */
  applyDeviceStatus(msg: DeviceStatusMessage): boolean {
    this.lastSeenAt = Date.now();
    const deviceKey = `${Math.round(msg.batteryLevel)}|${msg.isCharging ? 1 : 0}`;
    const changed = this.lastDeviceStatusKey !== deviceKey;
    this.lastDeviceStatusKey = deviceKey;
    this.lowBattery.update(msg);
    return changed;
  }

  /** この端末の接続まわりの状態を初期化する（ペアリング解除時） */
  resetState(): void {
    this.wsConnected = false;
    this.transport = null;
    this.lastDeviceStatusKey = null;
    this.lastWsNetworkKey = null;
    this.findPhoneActive = false;
    this.phoneScreenState = { active: false, width: 0, height: 0, reason: null };
    this.lowBattery.clearStatus();
  }

  // ---- 中継（クラウド）----

  setRelayScreenSubscribed(active: boolean): void {
    if (this.relayScreenSubscribed === active) return;
    this.relayScreenSubscribed = active;
    this.lastRelayScreenFrameAt = 0;
    if (active) {
      // 中継時は常に low 画質固定
      this.hooks.forceLowQuality();
    }
    this.hooks.onScreenSubscriptionChanged();
  }

  /** PC 画面フレームを中継へ流す（中継のみ・4fps に制限して無料枠を節約）。流したら true */
  forwardPcScreenFrame(packedFrame: Buffer, now = Date.now()): boolean {
    if (!this.relayScreenSubscribed || !this.isViaRelay() || !this.relayTunnel?.isConnected()) {
      return false;
    }
    // 4fps の制限は中継だけ。P2P では外す（送信待ちが溜まったときはトンネル側で捨てる）
    if (!this.isP2pActive() && now - this.lastRelayScreenFrameAt < RELAY_SCREEN_FRAME_INTERVAL_MS) {
      return false;
    }
    this.lastRelayScreenFrameAt = now;
    this.relayTunnel.sendPcScreenFrame(packedFrame);
    return true;
  }

  stopRelay(reason: 'idle' | 'disabled' = 'idle'): void {
    this.p2p?.dispose();
    this.p2p = null;
    this.setRelayScreenSubscribed(false);
    this.relayTunnel?.stop(reason);
    this.relayTunnel = null;
    this.relayTunnelConfigKey = null;
  }

  /**
   * 無料枠節約ルールに従って中継接続を管理する:
   * - 直結 WS 接続中、スリープ中、relayEnabled=false、relayUrl 未設定時は即切断
   * - 未接続＆非スリープ＆relayEnabled＆relayUrl 非空時のみ接続
   */
  syncRelay(): void {
    const settings = this.hooks.getSettings();
    const relayUrl = settings.relayUrl.trim();
    const directWsActive = this.hooks.hasDirectWs(this.deviceId);

    if (!settings.relayEnabled) {
      this.stopRelay('disabled');
      this.relayState = 'disabled';
      this.relayError = null;
      return;
    }

    if (!relayUrl || !isValidHttpUrl(relayUrl) || directWsActive || this.hooks.isSystemSuspended()) {
      this.stopRelay('idle');
      this.relayState = 'idle';
      this.relayError =
        relayUrl && !isValidHttpUrl(relayUrl) ? '中継サーバー URL の形式が不正です。' : null;
      return;
    }

    const configKey = `${relayUrl}|${this.authToken}`;
    if (this.relayTunnel && this.relayTunnelConfigKey === configKey) {
      this.relayTunnel.start();
      return;
    }

    this.p2p?.dispose();
    this.p2p = null;
    this.setRelayScreenSubscribed(false);
    this.relayTunnel?.stop('idle');
    this.relayTunnelConfigKey = configKey;

    const tunnel = new RelayTunnelClient({
      relayUrl,
      authToken: this.authToken,
      localPcPort: () => this.hooks.getLocalPcPort(),
      pcCertFingerprint: () => this.hooks.getPcCertFingerprint(),
      onStateChange: (nextState, err) => {
        if (this.relayTunnel !== tunnel) return;
        this.relayState = nextState;
        this.relayError = err;
        this.hooks.onChanged();
      },
      onPeerOnlineChange: (peerOnline) => {
        if (this.relayTunnel !== tunnel) return;
        if (peerOnline) {
          // 中継につなぎ直したので、P2P の再試行の待ち時間は解除する
          this.p2p?.onRelayReconnected();
          this.lastSeenAt = Date.now();
          if (!this.hooks.hasDirectWs(this.deviceId)) {
            this.transport = 'relay';
            this.isMetered = true;
          }
        } else {
          // 中継が切れるとシグナリングも送れないので、P2P も閉じて待つ
          this.p2p?.closeForRelayDown();
          this.setRelayScreenSubscribed(false);
          if (!this.hooks.hasDirectWs(this.deviceId) && this.transport === 'relay') {
            this.transport = null;
            this.lastWsNetworkKey = null;
            this.phoneScreenState = { ...this.phoneScreenState, active: false };
          }
        }
        this.hooks.onChanged();
      },
      onWsJson: (rawText) => {
        if (this.relayTunnel !== tunnel) return;
        this.hooks.dispatchWs(this.deviceId, rawText);
      },
      onPcScreenControl: (ctrl: RelayScreenControlMessage) => {
        if (this.relayTunnel !== tunnel) return;
        if (ctrl.action === 'start') {
          this.applyRelayScreenQuality(ctrl.quality);
          this.setRelayScreenSubscribed(true);
        } else if (ctrl.action === 'stop') {
          this.setRelayScreenSubscribed(false);
        } else if (ctrl.action === 'quality') {
          this.applyRelayScreenQuality(ctrl.quality);
        }
      },
      onWebrtcSignal: (payload) => {
        if (this.relayTunnel !== tunnel) return;
        this.p2p?.handleSignal(payload);
      }
    });

    this.relayTunnel = tunnel;
    this.setupP2p(tunnel);
    tunnel.start();
  }

  /**
   * 中継経由の PC 画面の画質。中継時は low に固定し、P2P のときはスマホが選んだ画質（既定 low）にする。
   */
  private applyRelayScreenQuality(requested: ScreenQuality | undefined): void {
    if (this.isP2pActive() && this.hooks.setScreenQuality) {
      this.hooks.setScreenQuality(requested ?? 'low');
    } else {
      this.hooks.forceLowQuality();
    }
  }

  /** このトンネル用の P2P を用意する（実体を作れない環境では何もしない） */
  private setupP2p(tunnel: RelayTunnelClient): void {
    const createHost = this.hooks.createP2pHost;
    if (!createHost) return;
    const link: P2pLink = new P2pLink({
      createHost,
      sendSignal: (payload) => tunnel.sendWebrtcSignal(payload),
      onFrame: (frame) => {
        if (this.relayTunnel !== tunnel) return;
        tunnel.ingestP2pFrame(frame);
      },
      onOpenChanged: (open) => {
        if (this.relayTunnel !== tunnel) return;
        if (!open && this.relayScreenSubscribed) {
          // P2P が切れて中継に戻ったので、画面の画質は low に戻す
          this.hooks.forceLowQuality();
        }
        this.hooks.onChanged();
      }
    });
    this.p2p = link;
    tunnel.setP2pPath({
      isOpen: () => link.isOpen(),
      send: (frame) => link.send(frame),
      bufferedAmount: () => link.bufferedAmount()
    });
  }

  // ---- 画面（Renderer）向けの投影 ----

  getConnectionState(net: DeviceNetworkSnapshot): ConnectionState {
    const relayConnected = this.isViaRelay();
    return {
      wsConnected: this.wsConnected || relayConnected,
      transport: this.effectiveTransport() ?? (relayConnected ? 'relay' : net.resolvedTransport),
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
  }

  toSummary(
    info: PairedDeviceInfo,
    isActive: boolean,
    net: DeviceNetworkSnapshot
  ): PairedDeviceRuntimeSummary {
    const relayConnected = this.isViaRelay();
    return {
      deviceId: info.deviceId,
      deviceName: info.deviceName,
      androidPort: info.androidPort,
      lastLanIp: info.lastLanIp,
      pairedAt: info.pairedAt,
      isActive,
      wsConnected: this.wsConnected || relayConnected,
      transport: this.effectiveTransport() ?? (relayConnected ? 'relay' : net.resolvedTransport),
      isMetered: this.isMetered,
      androidReachable: net.androidReachable || relayConnected,
      relayState: this.relayState,
      relayError: this.relayError,
      lastSeenAt: this.lastSeenAt,
      deviceStatus: this.lowBattery.getStatus(),
      findPhoneActive: this.findPhoneActive
    };
  }

  destroy(): void {
    this.stopRelay('idle');
    this.client?.setRelayRequester(null);
    this.client?.destroy();
    this.client = null;
  }
}
