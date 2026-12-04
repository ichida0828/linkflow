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
  tailscaleIp: string | null;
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

/**
 * IPv4 が Tailscale CGNAT 帯域（100.64.0.0/10: 100.64.0.0〜100.127.255.255）に属するか判定する。
 */
export function isTailscaleIp(ip: string): boolean {
  const octets = parseIpv4Octets(ip);
  if (!octets) return false;
  return octets[0] === 100 && octets[1] >= 64 && octets[1] <= 127;
}

/**
 * os.networkInterfaces() 相当のマップから LAN IPv4 一覧と Tailscale IP を抽出する。
 */
export function extractLocalNetworkInfo(
  interfaces: NodeJS.Dict<os.NetworkInterfaceInfo[]> = os.networkInterfaces()
): LocalNetworkInfo {
  const lanIps: string[] = [];
  let tailscaleIp: string | null = null;

  for (const [ifName, entries] of Object.entries(interfaces)) {
    if (!entries) continue;
    const lowerName = ifName.toLowerCase();
    for (const info of entries) {
      if (info.family !== 'IPv4' || info.internal) continue;
      const addr = info.address;
      if (!parseIpv4Octets(addr)) continue;

      if (isTailscaleIp(addr)) {
        if (!tailscaleIp) {
          tailscaleIp = addr;
        }
        continue;
      }

      // APIPA (169.254.0.0/16) は除外
      if (addr.startsWith('169.254.')) continue;

      // Tailscale インターフェース名が明示され、非 CGNAT IP の場合も通常は除外せず他と区別
      if (lowerName.includes('loopback')) continue;

      if (!lanIps.includes(addr)) {
        lanIps.push(addr);
      }
    }
  }

  return { lanIps, tailscaleIp };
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

function execFileText(command: string, args: string[], timeoutMs = 4000): Promise<string> {
  return new Promise((resolve, reject) => {
    execFile(command, args, { timeout: timeoutMs, windowsHide: true }, (err, stdout) => {
      if (err) {
        reject(err);
        return;
      }
      resolve(stdout ?? '');
    });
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
    ]);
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
  deviceTailscaleIp?: string | null;
  manualTailscaleIp?: string | null;
}

/**
 * 接続優先順（LAN → テザリングゲートウェイ → Tailscale IP）で接続候補を構築する。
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

  // 2. スマホテザリング直結（Wi-Fi デフォルトゲートウェイ）
  pushUnique(input.tetheringGatewayIp, 'tethering');

  // 3. Tailscale（手動設定が指定されていれば優先、続いて端末報告値）
  if (input.manualTailscaleIp && parseIpv4Octets(input.manualTailscaleIp)) {
    pushUnique(input.manualTailscaleIp, 'tailscale');
  }
  pushUnique(input.deviceTailscaleIp, 'tailscale');

  return candidates;
}

/** ゲートウェイ検出結果のキャッシュ有効期間（5分） */
export const GATEWAY_CACHE_TTL_MS = 5 * 60 * 1000;
/** 通常時のノック間隔 */
export const KNOCK_INTERVAL_MS = 15000;
/** スマホと WebSocket 接続中のノック間隔 */
export const KNOCK_INTERVAL_WS_CONNECTED_MS = 60000;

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
  /** スマホと WebSocket 接続中か（接続中はノック間隔を延ばす） */
  isWsConnected?: () => boolean;
  /** テスト用: ゲートウェイ検出関数の差し替え */
  gatewayDetector?: () => Promise<string | null>;
  now?: () => number;
}

export interface DiscoveryEvents {
  onStatusChanged?: (status: {
    pcHosts: string[];
    pcTailscaleIp: string | null;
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
  private readonly getClient: () => AndroidHttpsClient | null;
  private readonly events: DiscoveryEvents;

  private bonjour: Bonjour | null = null;
  private publishedService: Service | null = null;
  private knockTimer: NodeJS.Timeout | null = null;
  private running = false;
  private knockPort = PC_SERVER_PORT;
  private readonly options: DiscoveryOptions;
  private gatewayDetectedAt: number | null = null;
  private gatewayIpKey: string | null = null;

  private pcHosts: string[] = [];
  private pcTailscaleIp: string | null = null;
  private tetheringGatewayIp: string | null = null;
  private activeHost: string | null = null;
  private androidReachable = false;
  private lastKnockAt: number | null = null;
  private resolvedTransport: TransportType | null = null;
  private lastEmittedStateKey: string | null = null;

  constructor(
    security: SecurityManager,
    getClient: () => AndroidHttpsClient | null,
    events: DiscoveryEvents = {},
    options: DiscoveryOptions = {}
  ) {
    this.options = options;
    this.security = security;
    this.getClient = getClient;
    this.events = events;
  }

  getNetworkSnapshot() {
    return {
      pcHosts: [...this.pcHosts],
      pcTailscaleIp: this.pcTailscaleIp,
      tetheringGatewayIp: this.tetheringGatewayIp,
      activeHost: this.activeHost,
      androidReachable: this.androidReachable,
      lastKnockAt: this.lastKnockAt,
      resolvedTransport: this.resolvedTransport
    };
  }

  /**
   * 現在の PC 側到達可能ホスト一覧（LAN + Tailscale）を収集する。
   */
  refreshLocalHosts(): { pcHosts: string[]; pcTailscaleIp: string | null } {
    const info = extractLocalNetworkInfo();
    const settings = this.security.getSettings();
    const manualTs =
      settings.manualTailscaleIp && parseIpv4Octets(settings.manualTailscaleIp)
        ? settings.manualTailscaleIp.trim()
        : null;

    this.pcTailscaleIp = info.tailscaleIp ?? manualTs;
    const hosts = [...info.lanIps];
    if (this.pcTailscaleIp && !hosts.includes(this.pcTailscaleIp)) {
      hosts.push(this.pcTailscaleIp);
    }
    this.pcHosts = hosts;
    return { pcHosts: hosts, pcTailscaleIp: this.pcTailscaleIp };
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
      // mDNS バインド失敗時もテザリング/Tailscale 経路で継続する
    }

    this.emitStatus();
    this.running = true;
    this.knockPort = pcPort;
    void this.refreshGateway(true)
      .then(() => this.knockOnce(pcPort))
      .finally(() => this.scheduleNextKnock());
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

  /** 接続状態に応じた間隔で次回ノックを予約する（自己再スケジュール） */
  private scheduleNextKnock(): void {
    if (!this.running) return;
    if (this.knockTimer) clearTimeout(this.knockTimer);
    const interval = this.options.isWsConnected?.()
      ? KNOCK_INTERVAL_WS_CONNECTED_MS
      : KNOCK_INTERVAL_MS;
    this.knockTimer = setTimeout(() => {
      this.knockTimer = null;
      void this.knockOnce(this.knockPort).finally(() => this.scheduleNextKnock());
    }, interval);
  }

  /** WS 切断時などに即座にノックして、以降の予約を引き直す */
  kick(): void {
    if (!this.running) return;
    if (this.knockTimer) {
      clearTimeout(this.knockTimer);
      this.knockTimer = null;
    }
    void this.knockOnce(this.knockPort).finally(() => this.scheduleNextKnock());
  }

  stop(): void {
    this.running = false;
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
   * 優先順位に従って Android :51821 へ /api/knock を試行する。
   */
  async knockOnce(pcPort = PC_SERVER_PORT): Promise<boolean> {
    const { pcHosts } = this.refreshLocalHosts();
    await this.refreshGateway();

    const paired = this.security.getPairedDevice();
    const client = this.getClient();
    if (!paired || !client) {
      this.androidReachable = false;
      this.activeHost = null;
      this.emitStatus();
      return false;
    }

    const settings = this.security.getSettings();
    const candidates = buildAndroidHostCandidates({
      lastLanIp: paired.lastLanIp,
      tetheringGatewayIp: this.tetheringGatewayIp,
      deviceTailscaleIp: paired.tailscaleIp,
      manualTailscaleIp: settings.manualTailscaleIp
    });

    for (const candidate of candidates) {
      try {
        const res = await client.knock(candidate.host, paired.androidPort, pcHosts, pcPort);
        if (res.ok) {
          this.activeHost = candidate.host;
          this.androidReachable = true;
          this.lastKnockAt = Date.now();
          this.resolvedTransport = candidate.transport;

          if (res.tailscaleIp && res.tailscaleIp !== paired.tailscaleIp) {
            this.security.updatePairedDeviceNetwork({ tailscaleIp: res.tailscaleIp });
          }
          this.emitStatus();
          return true;
        }
      } catch {
        // 次の接続候補を試行
      }
    }

    this.androidReachable = false;
    this.emitStatus();
    return false;
  }

  /**
   * Android へファイルを送信・写真取得する際に使う最優先ホストを返す。
   */
  resolveBestTargetHost(): string | null {
    if (this.activeHost) return this.activeHost;
    const paired = this.security.getPairedDevice();
    if (!paired) return null;
    const settings = this.security.getSettings();
    const candidates = buildAndroidHostCandidates({
      lastLanIp: paired.lastLanIp,
      tetheringGatewayIp: this.tetheringGatewayIp,
      deviceTailscaleIp: paired.tailscaleIp,
      manualTailscaleIp: settings.manualTailscaleIp
    });
    return candidates[0]?.host ?? null;
  }

  private emitStatus(): void {
    const snapshot = this.getNetworkSnapshot();
    const stateKey = [
      snapshot.androidReachable ? '1' : '0',
      snapshot.activeHost ?? '',
      snapshot.resolvedTransport ?? '',
      snapshot.pcTailscaleIp ?? '',
      snapshot.tetheringGatewayIp ?? '',
      snapshot.pcHosts.join(',')
    ].join('|');
    if (this.lastEmittedStateKey === stateKey) {
      return;
    }
    this.lastEmittedStateKey = stateKey;
    this.events.onStatusChanged?.(snapshot);
  }
}

export interface TailscalePeerSummary {
  hostName: string;
  ip: string;
  os?: string;
  online: boolean;
}

export interface TailscaleStatusSummary {
  available: boolean;
  selfIp: string | null;
  onlinePeers: TailscalePeerSummary[];
  error?: string;
}

function pickFirstTailscaleIpv4(ips: unknown): string | null {
  if (!Array.isArray(ips)) return null;
  const ipv4Candidates = ips.filter(
    (entry): entry is string => typeof entry === 'string' && parseIpv4Octets(entry) !== null
  );
  const cgnat = ipv4Candidates.find((ip) => isTailscaleIp(ip));
  return cgnat ?? ipv4Candidates[0] ?? null;
}

/**
 * `tailscale status --json` の生 JSON 文字列をパースして自端末 IP とオンラインピア一覧を抽出する。
 */
export function parseTailscaleStatusJson(rawJson: string): TailscaleStatusSummary {
  if (typeof rawJson !== 'string' || !rawJson.trim()) {
    return {
      available: false,
      selfIp: null,
      onlinePeers: [],
      error: 'Tailscale status の出力が空です。'
    };
  }

  let parsed: unknown;
  try {
    parsed = JSON.parse(rawJson);
  } catch (err) {
    return {
      available: false,
      selfIp: null,
      onlinePeers: [],
      error: `Tailscale status JSON の解析に失敗しました: ${err instanceof Error ? err.message : String(err)}`
    };
  }

  if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
    return {
      available: false,
      selfIp: null,
      onlinePeers: [],
      error: 'Tailscale status JSON の形式が不正です。'
    };
  }

  const obj = parsed as Record<string, unknown>;
  const selfObj =
    obj.Self && typeof obj.Self === 'object' && !Array.isArray(obj.Self)
      ? (obj.Self as Record<string, unknown>)
      : null;
  const selfIp = selfObj ? pickFirstTailscaleIpv4(selfObj.TailscaleIPs) : null;

  const backendState = typeof obj.BackendState === 'string' ? obj.BackendState : null;
  if (backendState && backendState !== 'Running') {
    return {
      available: false,
      selfIp,
      onlinePeers: [],
      error: `Tailscale が稼働中ではありません (状態: ${backendState})`
    };
  }

  const onlinePeers: TailscalePeerSummary[] = [];
  if (obj.Peer && typeof obj.Peer === 'object' && !Array.isArray(obj.Peer)) {
    for (const rawPeer of Object.values(obj.Peer as Record<string, unknown>)) {
      if (!rawPeer || typeof rawPeer !== 'object' || Array.isArray(rawPeer)) continue;
      const peer = rawPeer as Record<string, unknown>;
      const online = peer.Online === true;
      if (!online) continue;

      const ip = pickFirstTailscaleIpv4(peer.TailscaleIPs);
      if (!ip) continue;

      const hostNameRaw =
        typeof peer.HostName === 'string' && peer.HostName.trim()
          ? peer.HostName.trim()
          : typeof peer.DNSName === 'string' && peer.DNSName.trim()
            ? peer.DNSName.trim().split('.')[0]
            : ip;

      const peerSummary: TailscalePeerSummary = {
        hostName: hostNameRaw,
        ip,
        online: true
      };
      if (typeof peer.OS === 'string' && peer.OS.trim()) {
        peerSummary.os = peer.OS.trim();
      }
      onlinePeers.push(peerSummary);
    }
  }

  return {
    available: true,
    selfIp,
    onlinePeers
  };
}

export interface ConnectionDiagnosticsOptions {
  interfaces?: NodeJS.Dict<os.NetworkInterfaceInfo[]>;
  wifiGatewayResolver?: () => Promise<string | null>;
  tailscaleStatusRunner?: () => Promise<string>;
  pairedDevice?: PairedDeviceInfo | null;
  manualTailscaleIp?: string;
  serverListening?: boolean;
  pcPort?: number;
  healthChecker?: (host: string, port: number) => Promise<HealthResponse>;
  client?: Pick<AndroidHttpsClient, 'health'> | null;
  now?: () => number;
}

/**
 * Phase 4: ローカル LAN・テザリングゲートウェイ・Tailscale・PC サーバー・Android 到達性を一括診断する。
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

  // 3. Tailscale CLI 状態確認
  const tsRunner =
    options.tailscaleStatusRunner ?? (() => execFileText('tailscale', ['status', '--json'], 4000));
  let tailscaleCheck: DiagnosticCheckItem;
  try {
    const rawTs = await tsRunner();
    const parsedTs = parseTailscaleStatusJson(rawTs);
    if (parsedTs.available) {
      const effectiveSelfIp = parsedTs.selfIp ?? localInfo.tailscaleIp;
      tailscaleCheck = {
        name: 'Tailscale 接続状態',
        ok: true,
        detail: `稼働中（自端末 IP: ${effectiveSelfIp ?? '未割当'} / オンラインピア: ${parsedTs.onlinePeers.length} 台）`
      };
    } else {
      tailscaleCheck = {
        name: 'Tailscale 接続状態',
        ok: false,
        detail: parsedTs.error ?? 'Tailscale が利用できません'
      };
    }
  } catch (err) {
    const reason = err instanceof Error ? err.message : String(err);
    tailscaleCheck = {
      name: 'Tailscale 接続状態',
      ok: false,
      detail: `Tailscale CLI 実行失敗（未導入または未起動）: ${reason}${localInfo.tailscaleIp ? ` / 検出 IP: ${localInfo.tailscaleIp}` : ''}`
    };
  }
  checks.push(tailscaleCheck);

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
    androidDetail = 'ペアリング済みの Android 端末がありません';
  } else if (!healthChecker) {
    androidDetail = 'Android ヘルスチェッククライアントが初期化されていません';
  } else {
    const candidates = buildAndroidHostCandidates({
      lastLanIp: paired.lastLanIp,
      tetheringGatewayIp: gatewayIp,
      deviceTailscaleIp: paired.tailscaleIp,
      manualTailscaleIp: options.manualTailscaleIp
    });

    if (candidates.length === 0) {
      androidDetail = '試行可能な Android 接続先 IP（LAN / テザリング / Tailscale）がありません';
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
        androidDetail = `すべての接続候補へ到達できませんでした（${errors.join(' / ')}）`;
      }
    }
  }

  checks.push({
    name: 'Android /api/health 到達性',
    ok: androidReachableOk,
    detail: androidDetail
  });

  const okCount = checks.filter((c) => c.ok).length;
  const summary = androidReachableOk
    ? `診断完了 (${okCount}/${checks.length} 項目正常): Android 端末へ到達可能です。`
    : `診断完了 (${okCount}/${checks.length} 項目正常): Android 端末へ到達できません。ネットワークまたはファイアウォール設定を確認してください。`;

  return {
    testedAt,
    checks,
    summary
  };
}
