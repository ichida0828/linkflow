import type os from 'node:os';
import { describe, expect, it } from 'vitest';
import {
  buildAndroidHostCandidates,
  extractLocalNetworkInfo,
  parseWifiGatewayFromIpconfig,
  decodeConsoleOutput
} from '../electron/discovery';

describe('discovery: LAN とテザリング候補解決', () => {
  it('ネットワークインターフェース一覧から LAN IP を抽出する', () => {
    const fakeInterfaces = {
      Loopback: [
        { address: '127.0.0.1', family: 'IPv4', internal: true }
      ],
      'Wi-Fi': [
        { address: 'fe80::1', family: 'IPv6', internal: false },
        { address: '192.168.1.104', family: 'IPv4', internal: false }
      ],
      vEthernet: [
        { address: '169.254.10.1', family: 'IPv4', internal: false }
      ]
    } as unknown as NodeJS.Dict<os.NetworkInterfaceInfo[]>;

    const result = extractLocalNetworkInfo(fakeInterfaces);
    expect(result.lanIps).toEqual(['192.168.1.104']);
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

  it('接続候補を LAN → テザリングゲートウェイの優先順で重複なく構築する', () => {
    const candidates = buildAndroidHostCandidates({
      lastLanIp: '192.168.1.50',
      tetheringGatewayIp: '192.168.43.1'
    });

    expect(candidates).toEqual([
      { host: '192.168.1.50', transport: 'lan' },
      { host: '192.168.43.1', transport: 'tethering' }
    ]);

    const deduped = buildAndroidHostCandidates({
      lastLanIp: '192.168.43.1',
      tetheringGatewayIp: '192.168.43.1'
    });
    expect(deduped).toEqual([
      { host: '192.168.43.1', transport: 'lan' }
    ]);
  });
});

describe('decodeConsoleOutput', () => {
  // 日本語版 Windows の ipconfig は Shift_JIS で出力される（テザリング中の実際の出力を模した例）
  const sjisIpconfig = [
    'Windows IP 構成',
    '',
    'Wireless LAN adapter Wi-Fi:',
    '',
    '   IPv4 アドレス . . . . . . . . . . . .: 10.51.122.207',
    '   サブネット マスク . . . . . . . . . .: 255.255.255.0',
    '   デフォルト ゲートウェイ . . . . . . .: 10.51.122.114',
    ''
  ].join('\r\n');

  function toShiftJis(text: string): Buffer {
    // テスト用の最小エンコーダー（ASCII と、この例で使うカタカナ・漢字だけ）
    const table: Record<string, number[]> = {
      構: [0x8d, 0x5c], 成: [0x90, 0xac],
      ア: [0x83, 0x41], ド: [0x83, 0x68], レ: [0x83, 0x8c], ス: [0x83, 0x58],
      サ: [0x83, 0x54], ブ: [0x83, 0x75], ネ: [0x83, 0x6c], ッ: [0x83, 0x62], ト: [0x83, 0x67],
      マ: [0x83, 0x7d], ク: [0x83, 0x4e],
      デ: [0x83, 0x66], フ: [0x83, 0x74], ォ: [0x83, 0x48], ル: [0x83, 0x8b],
      ゲ: [0x83, 0x51], ー: [0x81, 0x5b], ウ: [0x83, 0x45], ェ: [0x83, 0x46], イ: [0x83, 0x43]
    };
    const bytes: number[] = [];
    for (const ch of text) {
      if (ch.charCodeAt(0) < 0x80) bytes.push(ch.charCodeAt(0));
      else if (table[ch]) bytes.push(...table[ch]);
      else throw new Error(`no mapping for ${ch}`);
    }
    return Buffer.from(bytes);
  }

  it('Shift_JIS の ipconfig 出力を読み直し、テザリングのゲートウェイを検出できる', () => {
    const buf = toShiftJis(sjisIpconfig);
    // UTF-8 のまま読むと文字化けして検出できない（修正前の状態）
    expect(parseWifiGatewayFromIpconfig(buf.toString('utf8'))).toBeNull();
    const decoded = decodeConsoleOutput(buf);
    expect(decoded).toContain('デフォルト ゲートウェイ');
    expect(parseWifiGatewayFromIpconfig(decoded)).toBe('10.51.122.114');
  });

  it('UTF-8 の出力はそのまま返す', () => {
    const text = 'Default Gateway . . . : 172.20.10.1';
    expect(decodeConsoleOutput(Buffer.from(text, 'utf8'))).toBe(text);
  });
});
