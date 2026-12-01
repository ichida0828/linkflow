import type os from 'node:os';
import { describe, expect, it } from 'vitest';
import {
  buildAndroidHostCandidates,
  extractLocalNetworkInfo,
  isTailscaleIp,
  parseWifiGatewayFromIpconfig
} from '../electron/discovery';

describe('discovery: Tailscale (100.64.0.0/10) とテザリング候補解決', () => {
  it('Tailscale CGNAT 帯域 100.64.0.0/10 の境界値を正確に判定する', () => {
    expect(isTailscaleIp('100.63.255.255')).toBe(false);
    expect(isTailscaleIp('100.64.0.0')).toBe(true);
    expect(isTailscaleIp('100.100.50.25')).toBe(true);
    expect(isTailscaleIp('100.127.255.255')).toBe(true);
    expect(isTailscaleIp('100.128.0.0')).toBe(false);
    expect(isTailscaleIp('192.168.1.1')).toBe(false);
    expect(isTailscaleIp('999.64.0.1')).toBe(false);
  });

  it('ネットワークインターフェース一覧から LAN IP と Tailscale IP を分離抽出する', () => {
    const fakeInterfaces = {
      Loopback: [
        { address: '127.0.0.1', family: 'IPv4', internal: true }
      ],
      'Wi-Fi': [
        { address: 'fe80::1', family: 'IPv6', internal: false },
        { address: '192.168.10.24', family: 'IPv4', internal: false }
      ],
      Tailscale: [
        { address: '100.88.12.34', family: 'IPv4', internal: false }
      ],
      vEthernet: [
        { address: '169.254.10.1', family: 'IPv4', internal: false }
      ]
    } as unknown as NodeJS.Dict<os.NetworkInterfaceInfo[]>;

    const result = extractLocalNetworkInfo(fakeInterfaces);
    expect(result.lanIps).toEqual(['192.168.10.24']);
    expect(result.tailscaleIp).toBe('100.88.12.34');
  });

  it('日本語・英語 Windows の ipconfig 出力から Wi-Fi デフォルトゲートウェイ IP を抽出する', () => {
    const jpIpconfig = `
Windows IP 構成

イーサネット アダプター イーサネット:
   メディア状態. . . . . . . . . . . . : メディアは接続されていません

ワイヤレス LAN アダプター Wi-Fi:
   接続固有の DNS サフィックス . . . . . :
   リンクローカル IPv6 アドレス. . . . : fe80::1234
   IPv4 アドレス . . . . . . . . . . . : 192.168.43.120
   サブネット マスク . . . . . . . . . : 255.255.255.0
   デフォルト ゲートウェイ . . . . . . . : fe80::1
                                          192.168.43.1
`;
    expect(parseWifiGatewayFromIpconfig(jpIpconfig)).toBe('192.168.43.1');

    const enIpconfig = `
Wireless LAN adapter Wi-Fi:
   IPv4 Address. . . . . . . . . . . : 172.20.10.4
   Default Gateway . . . . . . . . . : 172.20.10.1
`;
    expect(parseWifiGatewayFromIpconfig(enIpconfig)).toBe('172.20.10.1');
  });

  it('接続候補を LAN → テザリングゲートウェイ → Tailscale の優先順で重複なく構築する', () => {
    const candidates = buildAndroidHostCandidates({
      lastLanIp: '192.168.1.50',
      tetheringGatewayIp: '192.168.43.1',
      manualTailscaleIp: '100.70.1.2',
      deviceTailscaleIp: '100.70.1.9'
    });

    expect(candidates).toEqual([
      { host: '192.168.1.50', transport: 'lan' },
      { host: '192.168.43.1', transport: 'tethering' },
      { host: '100.70.1.2', transport: 'tailscale' },
      { host: '100.70.1.9', transport: 'tailscale' }
    ]);

    const deduped = buildAndroidHostCandidates({
      lastLanIp: '192.168.43.1',
      tetheringGatewayIp: '192.168.43.1',
      deviceTailscaleIp: '100.70.1.9'
    });
    expect(deduped).toEqual([
      { host: '192.168.43.1', transport: 'lan' },
      { host: '100.70.1.9', transport: 'tailscale' }
    ]);
  });
});
