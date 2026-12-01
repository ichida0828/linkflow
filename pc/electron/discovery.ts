import { execFile } from 'node:child_process';
import os from 'node:os';
import Bonjour, { type Service } from 'bonjour-service';
import type { AndroidHttpsClient } from './client';
import { MDNS_SERVICE_TYPE, PC_SERVER_PORT, PROTOCOL_VERSION, type TransportType } from './protocol';
import type { SecurityManager } from './security';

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
 */
export async function detectWifiGatewayIp(): Promise<string | null> {
  if (process.platform !== 'win32') return null;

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
    // PowerShell 取得失敗時は ipconfig へフォールバック
  }

  try {
    const ipconfigOut = await execFileText('ipconfig', []);
    return parseWifiGatewayFromIpconfig(ipconfigOut);
  } catch {
    return null;
  }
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

  private pcHosts: string[] = [];
  private pcTailscaleIp: string | null = null;
  private tetheringGatewayIp: string | null = null;
  private activeHost: string | null = null;
  private androidReachable = false;
  private lastKnockAt: number | null = null;
  private resolvedTransport: TransportType | null = null;

  constructor(
    security: SecurityManager,
    getClient: () => AndroidHttpsClient | null,
    events: DiscoveryEvents = {}
  ) {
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
   * mDNS (_linkflow._tcp) 広告と定期ノックループを開始する。
   */
  async start(pcPort = PC_SERVER_PORT): Promise<void> {
    this.refreshLocalHosts();
    this.tetheringGatewayIp = await detectWifiGatewayIp();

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
    void this.knockOnce(pcPort);

    this.knockTimer = setInterval(() => {
      void this.knockOnce(pcPort);
    }, 15000);
  }

  stop(): void {
    if (this.knockTimer) {
      clearInterval(this.knockTimer);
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
    this.tetheringGatewayIp = await detectWifiGatewayIp();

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
    this.events.onStatusChanged?.(this.getNetworkSnapshot());
  }
}
