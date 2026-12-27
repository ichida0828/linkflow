import { execFile } from 'node:child_process';
import os from 'node:os';
import Bonjour, { type Service } from 'bonjour-service';
import type { AndroidHttpsClient } from './client';
import {
  MDNS_SERVICE_TYPE,
  PC_SERVER_PORT,
  PROTOCOL_VERSION,
  type HealthResponse,
  type TransportType
} from './protocol';
import { checkRelayHealth } from './relayTunnel';
import type { SecurityManager } from './security';
import type {
  ConnectionDiagnosticsResult,
  DiagnosticCheckItem,
  PairedDeviceInfo
} from './types';

export interface HostCandidate {
  host: string;
  transport: TransportType;
}

export interface LocalNetworkInfo {
  lanIps: string[];
}

const IPV4_REGEX = /^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$/;

/**
 * 文字列が有効な IPv4 アドレスか検証し、4オクテットの配列を返す。
 */
export function parseIpv4Octets(ip: string): [number, number, number, number] | null {
  const m = IPV4_REGEX.exec(ip.trim());
  if (!m) return null;
  const octets = [Number(m[1]), Number(m[2]), Number(m[3]), Number(m[4])] as [
    number,
    number,
    number,
    number
  ];
  if (octets.some((o) => o < 0 || o > 255)) return null;
  return octets;
}

/** スマートフォンが伝えてくる IP のうち、調べる数の上限 */
const MAX_REPORTED_LAN_IPS = 8;

/**
 * スマートフォンが伝えてきた IP の中から、この PC と同じサブネットにあるものを 1 つ選ぶ（無ければ null）。
 * 別の Wi-Fi にいるときの IP へ無駄にノックしないため、サブネットが合うものだけを使う。
 */
export function pickSameSubnetIp(
  reported: unknown,
  interfaces: NodeJS.Dict<os.NetworkInterfaceInfo[]> = os.networkInterfaces()
): string | null {
  if (!Array.isArray(reported)) return null;
  const toInt = (o: readonly number[]) => ((o[0] << 24) | (o[1] << 16) | (o[2] << 8) | o[3]) >>> 0;
  const locals: Array<{ addr: number; mask: number }> = [];
  for (const info of Object.values(interfaces).flatMap((entries) => entries ?? [])) {
    if (info.family !== 'IPv4' || info.internal || info.address.startsWith('169.254.')) continue;
    const addr = parseIpv4Octets(info.address);
    const mask = parseIpv4Octets(info.netmask ?? '');
    if (addr && mask && toInt(mask) !== 0) locals.push({ addr: toInt(addr), mask: toInt(mask) });
  }
  for (const value of reported.slice(0, MAX_REPORTED_LAN_IPS)) {
    if (typeof value !== 'string') continue;
    const octets = parseIpv4Octets(value);
    if (!octets) continue;
    const ip = toInt(octets);
    if (locals.some((l) => ip !== l.addr && (ip & l.mask) === (l.addr & l.mask))) return octets.join('.');
  }
  return null;
}

/**
 * os.networkInterfaces() 相当のマップから LAN IPv4 一覧を抽出する。
 */
export function extractLocalNetworkInfo(
  interfaces: NodeJS.Dict<os.NetworkInterfaceInfo[]> = os.networkInterfaces()
): LocalNetworkInfo {
  const lanIps: string[] = [];

  for (const [ifName, entries] of Object.entries(interfaces)) {
    if (!entries) continue;
    const lowerName = ifName.toLowerCase();
    if (lowerName.includes('loopback')) continue;

    for (const info of entries) {
      if (info.family !== 'IPv4' || info.internal) continue;
      const addr = info.address;
      if (!parseIpv4Octets(addr)) continue;

      // APIPA (169.254.0.0/16) は除外
      if (addr.startsWith('169.254.')) continue;

      if (!lanIps.includes(addr)) {
        lanIps.push(addr);
      }
    }
  }

  return { lanIps };
}

/**
 * Windows の ipconfig 出力（英語・日本語両対応）から Wi-Fi アダプターのデフォルトゲートウェイ IPv4 を抽出する。
 */
export function parseWifiGatewayFromIpconfig(output: string): string | null {
  const lines = output.split(/\r?\n/);
  let inWifiSection = false;
  let expectingGatewayContinuation = false;

  for (const rawLine of lines) {
    const trimmed = rawLine.trim();
    if (!trimmed) {
      expectingGatewayContinuation = false;
      continue;
    }

    // セクションヘッダ行（先頭に空白がなく末尾が ':'）
    if (!/^\s/.test(rawLine) && trimmed.endsWith(':')) {
      const header = trimmed.toLowerCase();
      inWifiSection =
        header.includes('wi-fi') ||
        header.includes('wireless') ||
        header.includes('wlan') ||
        header.includes('ワイヤレス');
      expectingGatewayContinuation = false;
      continue;
    }

    if (!inWifiSection) continue;

    if (expectingGatewayContinuation) {
      const m = /(\d{1,3}(?:\.\d{1,3}){3})/.exec(trimmed);
      if (m && parseIpv4Octets(m[1])) {
        return m[1];
      }
      expectingGatewayContinuation = false;
    }

    const lower = trimmed.toLowerCase();
    if (lower.includes('default gateway') || trimmed.includes('デフォルト ゲートウェイ')) {
      const colonIdx = trimmed.indexOf(':');
      if (colonIdx !== -1) {
        const afterColon = trimmed.slice(colonIdx + 1).trim();
        const m = /(\d{1,3}(?:\.\d{1,3}){3})/.exec(afterColon);
        if (m && parseIpv4Octets(m[1])) {
          return m[1];
        }
        // IPv6 が先に来て次の行に IPv4 が記載されるパターンに対応
        expectingGatewayContinuation = true;
      }
    }
  }

  return null;
}

/**
 * コマンドの出力を文字列にする。日本語版 Windows の ipconfig は Shift_JIS（cp932）で出力するため、
 * UTF-8 として読めない（置換文字が出る）ときは Shift_JIS として読み直す。
 * UTF-8 のままだと「デフォルト ゲートウェイ」が文字化けし、テザリングのゲートウェイを検出できなかった（2026-12-12 確認）。
 */
export function decodeConsoleOutput(buf: Buffer): string {
  const utf8 = buf.toString('utf8');
  if (!utf8.includes('\uFFFD')) return utf8;
  try {
    return new TextDecoder('shift_jis').decode(buf);
  } catch {
    return utf8;
  }
}

function execFileText(command: string, args: string[], timeoutMs = 4000): Promise<string> {
  return new Promise((resolve, reject) => {
    execFile(
      command,
      args,
      { timeout: timeoutMs, windowsHide: true, encoding: 'buffer' },
      (err, stdout) => {
        if (err) {
          reject(err);
          return;
        }
        resolve(decodeConsoleOutput(stdout ?? Buffer.alloc(0)));
      }
    );
  });
}

/**
 * Windows の Wi-Fi デフォルトゲートウェイ IP を自動検出する（テザリング時用）。
 * 高速な ipconfig を先に試し、取得できない場合のみ PowerShell へフォールバックする。
 */
export async function detectWifiGatewayIp(): Promise<string | null> {
  if (process.platform !== 'win32') return null;

  try {
    const ipconfigOut = await execFileText('ipconfig', []);
    const parsed = parseWifiGatewayFromIpconfig(ipconfigOut);
    if (parsed) {
      return parsed;
    }
  } catch {
    // ipconfig 取得失敗時は PowerShell へフォールバック
  }

  try {
    const psOut = await execFileText('powershell.exe', [
      '-NoProfile',
      '-NonInteractive',
      '-Command',
      "(Get-NetIPConfiguration | Where-Object { ($_.InterfaceAlias -match 'Wi-Fi|Wireless|WLAN') -and $_.IPv4DefaultGateway } | Select-Object -First 1).IPv4DefaultGateway.NextHop"
    ], POWERSHELL_GATEWAY_TIMEOUT_MS);
    const candidate = psOut.trim().split(/\r?\n/)[0]?.trim() ?? '';
    if (parseIpv4Octets(candidate)) {
      return candidate;
    }
  } catch {
    // PowerShell 取得も失敗した場合は null
  }

  return null;
}

export interface CandidateResolutionInput {
  lastLanIp?: string | null;
  tetheringGatewayIp?: string | null;
}

/**
 * 直結優先順（LAN → テザリングゲートウェイ）で接続候補を構築する。
 */
export function buildAndroidHostCandidates(input: CandidateResolutionInput): HostCandidate[] {
  const candidates: HostCandidate[] = [];
  const seen = new Set<string>();

  const pushUnique = (host: string | null | undefined, transport: TransportType) => {
    if (!host) return;
    const trimmed = host.trim();
    if (!trimmed || seen.has(trimmed)) return;
    seen.add(trimmed);
    candidates.push({ host: trimmed, transport });
  };

  // 1. LAN（同一 Wi-Fi）
  pushUnique(input.lastLanIp, 'lan');

  // 2. スマートフォンテザリング直結（Wi-Fi デフォルトゲートウェイ）
  pushUnique(input.tetheringGatewayIp, 'tethering');

  return candidates;
}

/** PowerShell でのゲートウェイ検出の待ち時間。この PC では起動から結果まで約 10 秒かかった（2026-12-12 確認） */
export const POWERSHELL_GATEWAY_TIMEOUT_MS = 20000;
/** ネットワークの切り替え（Wi-Fi ⇔ テザリングなど）を見張る間隔。プロセスを起動しない軽い確認だけ行う */
export const NETWORK_WATCH_INTERVAL_MS = 10000;
/** ゲートウェイ検出結果のキャッシュ有効期間（5分） */
export const GATEWAY_CACHE_TTL_MS = 5 * 60 * 1000;
/** 通常時のノック間隔 */
export const KNOCK_INTERVAL_MS = 15000;
/** スマートフォンと WebSocket 接続中のノック間隔 */
export const KNOCK_INTERVAL_WS_CONNECTED_MS = 60000;
/** 未接続・バックオフ時の最大ノック間隔 */
export const KNOCK_INTERVAL_MAX_BACKOFF_MS = 120000;

/**
 * 接続状態・連続失敗回数・バッテリー駆動有無から次回 /api/knock 間隔を計算する。
 */
export function resolveNextKnockIntervalMs(params: {
  isWsConnected: boolean;
  consecutiveFailures: number;
  onBattery?: boolean;
}): number {
  if (params.isWsConnected) {
    return params.onBattery ? KNOCK_INTERVAL_MAX_BACKOFF_MS : KNOCK_INTERVAL_WS_CONNECTED_MS;
  }
  const base = params.onBattery ? KNOCK_INTERVAL_MS * 2 : KNOCK_INTERVAL_MS;
  const exp = Math.max(0, Math.min(4, Math.floor(params.consecutiveFailures)));
  return Math.min(KNOCK_INTERVAL_MAX_BACKOFF_MS, base * (1 << exp));
}

/**
 * ゲートウェイを再検出すべきか判定する純粋関数。
 * ローカル IPv4 の集合が変わった、キャッシュが未取得、または TTL を超えたときに true。
 */
export function shouldRedetectGateway(input: {
  lastDetectedAt: number | null;
  lastIpKey: string | null;
  currentIpKey: string;
  now: number;
  ttlMs?: number;
}): boolean {
  if (input.lastDetectedAt === null || input.lastIpKey === null) return true;
  if (input.lastIpKey !== input.currentIpKey) return true;
  return input.now - input.lastDetectedAt >= (input.ttlMs ?? GATEWAY_CACHE_TTL_MS);
}

export interface DiscoveryOptions {
  /** スマートフォンと WebSocket 接続中か（接続中はノック間隔を延ばす）。deviceId は端末ごとの判定用 */
  isWsConnected?: (deviceId?: string) => boolean;
  /** PC がバッテリー駆動中か（駆動中はノック間隔を延ばす） */
  isOnBattery?: () => boolean;
  /** テスト用: ゲートウェイ検出関数の差し替え */
  gatewayDetector?: () => Promise<string | null>;
  now?: () => number;
}

/** 端末ごとの到達状態（複数端末では端末ごとに独立して管理する） */
interface DeviceReach {
  activeHost: string | null;
  androidReachable: boolean;
  lastKnockAt: number | null;
  resolvedTransport: TransportType | null;
  consecutiveFailures: number;
  /** 直近でノックを試した時刻（次の予定の判定用） */
  lastAttemptAt: number;
}

function createDeviceReach(): DeviceReach {
  return {
    activeHost: null,
    androidReachable: false,
    lastKnockAt: null,
    resolvedTransport: null,
    consecutiveFailures: 0,
    lastAttemptAt: 0
  };
}

export interface DiscoveryEvents {
  onStatusChanged?: (status: {
    pcHosts: string[];
    tetheringGatewayIp: string | null;
    activeHost: string | null;
    androidReachable: boolean;
    lastKnockAt: number | null;
    resolvedTransport: TransportType | null;
  }) => void;
}

/**
 * mDNS (_linkflow._tcp) 広告・ネットワーク検出・定期 /api/knock 接続維持を担うクラス。
 */
export class DiscoveryManager {
  private readonly security: SecurityManager;
  private readonly getClient: (deviceId?: string) => AndroidHttpsClient | null;
  private readonly events: DiscoveryEvents;

  private bonjour: Bonjour | null = null;
  private publishedService: Service | null = null;
  private knockTimer: NodeJS.Timeout | null = null;
  private networkWatchTimer: NodeJS.Timeout | null = null;
  private running = false;
  private paused = false;
  private knockPort = PC_SERVER_PORT;
  private readonly options: DiscoveryOptions;
  private gatewayDetectedAt: number | null = null;
  private gatewayIpKey: string | null = null;
  private lastHostIpKey = '';

  private pcHosts: string[] = [];
  private tetheringGatewayIp: string | null = null;
  /** 端末ごとの到達状態（キーは deviceId） */
  private readonly reach = new Map<string, DeviceReach>();
  private lastEmittedStateKey: string | null = null;

  constructor(
    security: SecurityManager,
    getClient: (deviceId?: string) => AndroidHttpsClient | null,
    events: DiscoveryEvents = {},
    options: DiscoveryOptions = {}
  ) {
    this.options = options;
    this.security = security;
    this.getClient = getClient;
    this.events = events;
  }

  /** ペアリング済みの全端末（security が複数端末に未対応のモックなら、単一端末として扱う） */
  private listDevices(): PairedDeviceInfo[] {
    const multi = (this.security as Partial<SecurityManager>).getPairedDevices;
    if (typeof multi === 'function') {
      return multi.call(this.security);
    }
    const single = this.security.getPairedDevice();
    return single ? [single] : [];
  }

  private activeDeviceId(): string | null {
    return this.security.getPairedDevice()?.deviceId ?? null;
  }

  private getReach(deviceId: string | null | undefined): DeviceReach {
    const id = deviceId ?? this.activeDeviceId();
    if (!id) return createDeviceReach();
    let entry = this.reach.get(id);
    if (!entry) {
      entry = createDeviceReach();
      this.reach.set(id, entry);
    }
    return entry;
  }

  /** 端末ごとの到達状態のスナップショット（deviceId 省略時はアクティブ端末） */
  getNetworkSnapshot(deviceId?: string) {
    const r = this.getReach(deviceId);
    return {
      pcHosts: [...this.pcHosts],
      tetheringGatewayIp: this.tetheringGatewayIp,
      activeHost: r.activeHost,
      androidReachable: r.androidReachable,
      lastKnockAt: r.lastKnockAt,
      resolvedTransport: r.resolvedTransport
    };
  }

  /** ペアリングを解除した端末の状態を捨てる */
  forgetDevice(deviceId: string): void {
    if (this.reach.delete(deviceId)) {
      this.emitStatus();
    }
  }

  /**
   * 現在の PC 側到達可能ホスト一覧（LAN IPv4）を収集する。
   */
  refreshLocalHosts(): { pcHosts: string[] } {
    const info = extractLocalNetworkInfo();
    this.pcHosts = [...info.lanIps];
    const nextIpKey = [...this.pcHosts].sort().join(',');
    if (this.lastHostIpKey !== nextIpKey) {
      this.lastHostIpKey = nextIpKey;
      for (const r of this.reach.values()) r.consecutiveFailures = 0;
    }
    return { pcHosts: [...this.pcHosts] };
  }

  /**
   * mDNS (_linkflow._tcp) 広告と定期ノックループを開始する（画面表示を待たせずバックグラウンドで探索開始）。
   */
  async start(pcPort = PC_SERVER_PORT): Promise<void> {
    this.refreshLocalHosts();
    this.lastEmittedStateKey = null;

    const identity = this.security.getOrCreateIdentity();
    try {
      this.bonjour = new Bonjour();
      this.publishedService = this.bonjour.publish({
        name: `LinkFlow-${identity.pcName}-${identity.pcId.slice(0, 6)}`,
        type: MDNS_SERVICE_TYPE,
        protocol: 'tcp',
        port: pcPort,
        txt: {
          pcId: identity.pcId,
          v: String(PROTOCOL_VERSION)
        }
      });
    } catch {
      // mDNS バインド失敗時もテザリング・クラウド中継経路で継続する
    }

    this.emitStatus();
    this.running = true;
    this.knockPort = pcPort;
    void this.refreshGateway(true)
      .then(() => this.knockOnce(pcPort))
      .finally(() => this.scheduleNextKnock());
    this.startNetworkWatch();
  }

  /**
   * PC の IPv4 アドレスの組が変わったら（Wi-Fi からテザリングへの切り替えなど）、次の予定を待たずにすぐノックする。
   * 失敗が続くとノック間隔は最大 2 分まで延びるため、これが無いとテザリングへ切り替えても直結に戻るまで長く待たされた。
   */
  private startNetworkWatch(): void {
    if (this.networkWatchTimer) clearInterval(this.networkWatchTimer);
    this.networkWatchTimer = setInterval(() => {
      if (!this.running || this.paused) return;
      const key = [...extractLocalNetworkInfo().lanIps].sort().join(',');
      if (key !== this.lastHostIpKey) {
        this.kick();
      }
    }, NETWORK_WATCH_INTERVAL_MS);
    this.networkWatchTimer.unref?.();
  }

  /**
   * ゲートウェイをキャッシュ付きで更新する。
   * ローカル IPv4 集合の変化または 5 分経過時のみ PowerShell/ipconfig を起動する。
   */
  private async refreshGateway(force = false): Promise<void> {
    const now = (this.options.now ?? Date.now)();
    const ipKey = [...this.pcHosts].sort().join(',');
    if (
      !force &&
      !shouldRedetectGateway({
        lastDetectedAt: this.gatewayDetectedAt,
        lastIpKey: this.gatewayIpKey,
        currentIpKey: ipKey,
        now
      })
    ) {
      return;
    }
    this.tetheringGatewayIp = await (this.options.gatewayDetector ?? detectWifiGatewayIp)();
    this.gatewayDetectedAt = now;
    this.gatewayIpKey = ipKey;
  }

  /** 端末ごとの次回ノック予定間隔（ms） */
  private getKnockIntervalMsFor(deviceId: string | null): number {
    return resolveNextKnockIntervalMs({
      isWsConnected: Boolean(this.options.isWsConnected?.(deviceId ?? undefined)),
      consecutiveFailures: this.getReach(deviceId).consecutiveFailures,
      onBattery: Boolean(this.options.isOnBattery?.())
    });
  }

  /** 現在の状態に応じた次回ノック予定間隔（ms・アクティブ端末の分。主にテスト用） */
  getCurrentKnockIntervalMs(): number {
    return this.getKnockIntervalMsFor(this.activeDeviceId());
  }

  /** 全端末のうち、いちばん早い予定の間隔（端末が無ければ既定の間隔） */
  private getNextTimerDelayMs(): number {
    const devices = this.listDevices();
    if (devices.length === 0) return this.getCurrentKnockIntervalMs();
    return Math.min(...devices.map((d) => this.getKnockIntervalMsFor(d.deviceId)));
  }

  /** 接続状態に応じた間隔で次回ノックを予約する（自己再スケジュール） */
  private scheduleNextKnock(): void {
    if (!this.running || this.paused) return;
    if (this.knockTimer) clearTimeout(this.knockTimer);
    const interval = this.getNextTimerDelayMs();
    this.knockTimer = setTimeout(() => {
      this.knockTimer = null;
      void this.knockDueDevices(this.knockPort).finally(() => this.scheduleNextKnock());
    }, interval);
  }

  /** 予定の時刻が来た端末だけノックする（接続済みの端末の間隔は延びたまま保つ） */
  private async knockDueDevices(pcPort: number): Promise<boolean> {
    const now = Date.now();
    const due = this.listDevices().filter((d) => {
      const r = this.getReach(d.deviceId);
      // タイマーの誤差を見込んで 50ms 手前から「予定時刻」とみなす
      return now - r.lastAttemptAt >= this.getKnockIntervalMsFor(d.deviceId) - 50;
    });
    if (due.length === 0) return false;
    return this.knockDevices(
      due.map((d) => d.deviceId),
      pcPort
    );
  }

  /**
   * WS 切断時などに即座にノックして、以降の予約を引き直す。
   * deviceId を渡すと、その端末だけを（失敗回数を戻して）すぐ探し直す。
   */
  kick(deviceId?: string): void {
    if (!this.running || this.paused) return;
    if (deviceId) {
      this.getReach(deviceId).consecutiveFailures = 0;
    } else {
      for (const r of this.reach.values()) r.consecutiveFailures = 0;
    }
    if (this.knockTimer) {
      clearTimeout(this.knockTimer);
      this.knockTimer = null;
    }
    const task = deviceId ? this.knockDevice(deviceId, this.knockPort) : this.knockOnce(this.knockPort);
    void task.finally(() => this.scheduleNextKnock());
  }

  /**
   * 中継・P2P でつながっているスマートフォンが、今の IP を伝えてきたとき。
   * この PC と同じ LAN にいれば、覚えている IP を直してすぐノックし、直結に戻す。
   * （IP は直結したときにしか覚え直さないため、これが無いと古い IP を探し続けて P2P のまま戻れなかった）
   */
  applyReportedLanIps(
    deviceId: string,
    reported: unknown,
    interfaces?: NodeJS.Dict<os.NetworkInterfaceInfo[]>
  ): boolean {
    const ip = pickSameSubnetIp(reported, interfaces);
    if (!ip) return false;
    const device = this.listDevices().find((d) => d.deviceId === deviceId);
    if (!device) return false;
    if (device.lastLanIp !== ip) {
      this.security.updatePairedDeviceNetwork({ lastLanIp: ip }, deviceId);
    }
    this.kick(deviceId);
    return true;
  }

  /** スリープ時などにノックタイマーを一時停止する（mDNS や稼働状態自体は維持）。 */
  pause(): void {
    this.paused = true;
    if (this.knockTimer) {
      clearTimeout(this.knockTimer);
      this.knockTimer = null;
    }
  }

  /** スリープ復帰時などに即ノックで探索を再開する。 */
  resume(): void {
    if (!this.running || !this.paused) return;
    this.paused = false;
    for (const r of this.reach.values()) r.consecutiveFailures = 0;
    this.kick();
  }

  stop(): void {
    this.running = false;
    this.paused = false;
    if (this.networkWatchTimer) {
      clearInterval(this.networkWatchTimer);
      this.networkWatchTimer = null;
    }
    for (const r of this.reach.values()) r.consecutiveFailures = 0;
    this.lastEmittedStateKey = null;
    if (this.knockTimer) {
      clearTimeout(this.knockTimer);
      this.knockTimer = null;
    }
    try {
      this.publishedService?.stop?.();
    } catch {
      // ignore
    }
    this.publishedService = null;
    try {
      this.bonjour?.destroy();
    } catch {
      // ignore
    }
    this.bonjour = null;
  }

  /**
   * 優先順位（LAN → テザリング）に従って、ペアリング済みの全端末へ Android :51821 の /api/knock を試行する。
   * 端末ごとに独立して試し、1 台でも到達できれば true。
   */
  async knockOnce(pcPort = PC_SERVER_PORT): Promise<boolean> {
    return this.knockDevices(
      this.listDevices().map((d) => d.deviceId),
      pcPort
    );
  }

  /** 指定した 1 台だけノックする（端末の追加直後などに使う） */
  async knockDevice(deviceId: string, pcPort = PC_SERVER_PORT): Promise<boolean> {
    return this.knockDevices([deviceId], pcPort);
  }

  private async knockDevices(deviceIds: string[], pcPort: number): Promise<boolean> {
    const { pcHosts } = this.refreshLocalHosts();
    await this.refreshGateway();

    const all = this.listDevices();
    // 解除された端末の状態を捨てる
    for (const id of [...this.reach.keys()]) {
      if (!all.some((d) => d.deviceId === id)) this.reach.delete(id);
    }

    if (all.length === 0) {
      this.emitStatus();
      return false;
    }

    const targets = all.filter((d) => deviceIds.includes(d.deviceId));
    const results = await Promise.all(
      targets.map((device) => this.knockSingle(device, pcHosts, pcPort))
    );
    this.emitStatus();
    return results.some(Boolean);
  }

  private async knockSingle(
    paired: PairedDeviceInfo,
    pcHosts: string[],
    pcPort: number
  ): Promise<boolean> {
    const r = this.getReach(paired.deviceId);
    r.lastAttemptAt = Date.now();
    const client = this.getClient(paired.deviceId);
    if (!client) {
      r.consecutiveFailures = 0;
      r.androidReachable = false;
      r.activeHost = null;
      r.resolvedTransport = null;
      return false;
    }

    const candidates = buildAndroidHostCandidates({
      lastLanIp: paired.lastLanIp,
      tetheringGatewayIp: this.tetheringGatewayIp
    });

    for (const candidate of candidates) {
      try {
        const res = await client.knock(candidate.host, paired.androidPort, pcHosts, pcPort);
        if (res.ok) {
          r.consecutiveFailures = 0;
          r.activeHost = candidate.host;
          r.androidReachable = true;
          r.lastKnockAt = Date.now();
          r.resolvedTransport = candidate.transport;
          return true;
        }
      } catch {
        // 次の接続候補を試行
      }
    }

    r.consecutiveFailures++;
    r.androidReachable = false;
    r.activeHost = null;
    r.resolvedTransport = null;
    return false;
  }

  /**
   * Android へファイルを送信・写真取得する際に使う直結最優先ホストを返す（deviceId 省略時はアクティブ端末）。
   */
  resolveBestTargetHost(deviceId?: string): string | null {
    const r = this.getReach(deviceId);
    if (r.activeHost) return r.activeHost;
    const paired = deviceId
      ? this.listDevices().find((d) => d.deviceId === deviceId)
      : this.security.getPairedDevice();
    if (!paired) return null;
    const candidates = buildAndroidHostCandidates({
      lastLanIp: paired.lastLanIp,
      tetheringGatewayIp: this.tetheringGatewayIp
    });
    return candidates[0]?.host ?? null;
  }

  private emitStatus(): void {
    const snapshot = this.getNetworkSnapshot();
    const activeId = this.activeDeviceId();
    // アクティブ以外の端末の状態が変わったときも通知できるよう、鍵に含める
    const othersKey = [...this.reach.entries()]
      .filter(([id]) => id !== activeId)
      .map(([id, r]) => `${id}:${r.androidReachable ? 1 : 0}:${r.activeHost ?? ''}:${r.resolvedTransport ?? ''}`)
      .sort()
      .join(';');
    const stateKey = [
      snapshot.androidReachable ? '1' : '0',
      snapshot.activeHost ?? '',
      snapshot.resolvedTransport ?? '',
      snapshot.tetheringGatewayIp ?? '',
      snapshot.pcHosts.join(','),
      ...(othersKey ? [othersKey] : [])
    ].join('|');
    if (this.lastEmittedStateKey === stateKey) {
      return;
    }
    this.lastEmittedStateKey = stateKey;
    this.events.onStatusChanged?.(snapshot);
  }
}

export interface ConnectionDiagnosticsOptions {
  interfaces?: NodeJS.Dict<os.NetworkInterfaceInfo[]>;
  wifiGatewayResolver?: () => Promise<string | null>;
  relayEnabled?: boolean;
  relayUrl?: string;
  relayPeerOnline?: boolean;
  relayHealthChecker?: (
    relayUrl: string
  ) => Promise<{ ok: boolean; latencyMs: number; detail: string }>;
  pairedDevice?: PairedDeviceInfo | null;
  serverListening?: boolean;
  pcPort?: number;
  healthChecker?: (host: string, port: number) => Promise<HealthResponse>;
  client?: Pick<AndroidHttpsClient, 'health'> | null;
  now?: () => number;
}

/**
 * ローカル LAN・テザリングゲートウェイ・クラウド中継・PC サーバー・Android 到達性を一括診断する。
 */
export async function runConnectionDiagnostics(
  options: ConnectionDiagnosticsOptions = {}
): Promise<ConnectionDiagnosticsResult> {
  const testedAt = (options.now ?? Date.now)();
  const checks: DiagnosticCheckItem[] = [];

  // 1. ローカル LAN IP 列挙
  const localInfo = extractLocalNetworkInfo(options.interfaces);
  checks.push({
    name: 'ローカル LAN IP',
    ok: localInfo.lanIps.length > 0,
    detail:
      localInfo.lanIps.length > 0
        ? `検出された LAN IP: ${localInfo.lanIps.join(', ')}`
        : '有効な LAN IPv4 アドレスが検出されませんでした'
  });

  // 2. テザリングゲートウェイ検出
  const gatewayResolver = options.wifiGatewayResolver ?? detectWifiGatewayIp;
  const gatewayIp = await gatewayResolver().catch(() => null);
  checks.push({
    name: 'テザリングゲートウェイ',
    ok: Boolean(gatewayIp),
    detail: gatewayIp
      ? `Wi-Fi デフォルトゲートウェイを検出しました: ${gatewayIp}`
      : 'Wi-Fi デフォルトゲートウェイ未検出（テザリング未使用時は問題ありません）'
  });

  // 3. クラウド中継疎通確認
  const relayEnabled = options.relayEnabled ?? true;
  const relayUrl = (options.relayUrl ?? '').trim();
  let relayCheck: DiagnosticCheckItem;
  if (!relayEnabled) {
    relayCheck = {
      name: 'クラウド中継',
      ok: false,
      detail: '設定で無効になっています（外出先でも接続する場合は「外出先の自動接続」を ON にしてください）'
    };
  } else if (!relayUrl) {
    relayCheck = {
      name: 'クラウド中継',
      ok: false,
      detail: '中継サーバー URL が未設定です（LAN / テザリングのみ利用中。外出先でも使う場合は URL を設定してください）'
    };
  } else {
    const checker = options.relayHealthChecker ?? ((url: string) => checkRelayHealth(url));
    const res = await checker(relayUrl).catch((err) => ({
      ok: false,
      latencyMs: 0,
      detail: err instanceof Error ? err.message : String(err)
    }));
    relayCheck = {
      name: 'クラウド中継',
      ok: res.ok,
      detail: res.ok
        ? `疎通成功 (${res.latencyMs} ms): ${relayUrl}`
        : `疎通失敗 (${relayUrl}): ${res.detail}`
    };
  }
  checks.push(relayCheck);

  // 4. PC 側ポート 51820 リスニングヒント
  const pcPort = options.pcPort ?? PC_SERVER_PORT;
  const serverListening = options.serverListening ?? true;
  checks.push({
    name: `PC サーバー待機 (ポート ${pcPort})`,
    ok: serverListening,
    detail: serverListening
      ? `ポート ${pcPort} で待機中です（接続できない場合は Windows ファイアウォールで TCP ${pcPort} の受信許可を確認してください）`
      : `ポート ${pcPort} のサーバーが起動していません`
  });

  // 5. Android /api/health 到達性確認
  const paired = options.pairedDevice ?? null;
  const healthChecker =
    options.healthChecker ??
    (options.client ? (host: string, port: number) => options.client!.health(host, port) : null);

  let androidReachableOk = false;
  let androidDetail = '';

  if (!paired) {
    androidDetail = 'ペアリング済みのスマートフォンがありません';
  } else if (!healthChecker) {
    if (options.relayPeerOnline) {
      androidReachableOk = true;
      androidDetail = 'クラウド中継経由でスマートフォンと接続中です';
    } else {
      androidDetail = 'Android ヘルスチェッククライアントが初期化されていません';
    }
  } else {
    const candidates = buildAndroidHostCandidates({
      lastLanIp: paired.lastLanIp,
      tetheringGatewayIp: gatewayIp
    });

    if (candidates.length === 0) {
      if (options.relayPeerOnline) {
        androidReachableOk = true;
        androidDetail = 'クラウド中継経由でスマートフォンと接続中です';
      } else {
        androidDetail = '試行可能な直結 IP（LAN / テザリング）がありません';
      }
    } else {
      const errors: string[] = [];
      for (const candidate of candidates) {
        try {
          const health = await healthChecker(candidate.host, paired.androidPort);
          androidReachableOk = true;
          androidDetail = `到達成功: ${candidate.host}:${paired.androidPort} (${candidate.transport}, 端末: ${health.deviceName})`;
          break;
        } catch (err) {
          errors.push(
            `${candidate.host}: ${err instanceof Error ? err.message : String(err)}`
          );
        }
      }
      if (!androidReachableOk) {
        if (options.relayPeerOnline) {
          androidReachableOk = true;
          androidDetail = `直結には到達できませんが、クラウド中継経由で接続中です（${errors.join(' / ')}）`;
        } else {
          androidDetail = `直結候補へ到達できませんでした（${errors.join(' / ')}）`;
        }
      }
    }
  }

  checks.push({
    name: 'Android 到達性',
    ok: androidReachableOk,
    detail: androidDetail
  });

  const okCount = checks.filter((c) => c.ok).length;
  const summary = androidReachableOk
    ? `診断完了 (${okCount}/${checks.length} 項目正常): スマートフォンへ到達可能です。`
    : `診断完了 (${okCount}/${checks.length} 項目正常): スマートフォンへ到達できません。ネットワークまたは中継設定を確認してください。`;

  return {
    testedAt,
    checks,
    summary
  };
}
