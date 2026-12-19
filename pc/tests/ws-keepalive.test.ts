import { describe, expect, it } from 'vitest';
import { decideKeepalive } from '../electron/wsKeepalive';
import { describeConnection } from '../src/ui/format';

describe('直結 WebSocket の生存確認', () => {
  const base = { lastInboundAt: 0, pingSentAt: null, nextPingInMs: null };

  it('予告がなければ 30 秒の無通信で ping を送り、10 秒答えがなければ切る', () => {
    expect(decideKeepalive({ ...base, now: 29_999 })).toBe('none');
    expect(decideKeepalive({ ...base, now: 30_000 })).toBe('ping');
    expect(decideKeepalive({ ...base, pingSentAt: 30_000, now: 39_999 })).toBe('none');
    expect(decideKeepalive({ ...base, pingSentAt: 30_000, now: 40_000 })).toBe('terminate');
  });

  it('予告した時刻を 3 秒過ぎたら確かめ、5 秒答えがなければ切る', () => {
    const active = { ...base, nextPingInMs: 15_000 };
    expect(decideKeepalive({ ...active, now: 17_999 })).toBe('none');
    expect(decideKeepalive({ ...active, now: 18_000 })).toBe('ping');
    expect(decideKeepalive({ ...active, pingSentAt: 18_000, now: 22_999 })).toBe('none');
    expect(decideKeepalive({ ...active, pingSentAt: 18_000, now: 23_000 })).toBe('terminate');
  });

  it('省電力中の長い予告では、ping を増やさず応答も長めに待つ', () => {
    const idle = { ...base, nextPingInMs: 35_000 };
    expect(decideKeepalive({ ...idle, now: 29_999 })).toBe('none');
    expect(decideKeepalive({ ...idle, now: 30_000 })).toBe('ping');
    expect(decideKeepalive({ ...idle, pingSentAt: 30_000, now: 36_000 })).toBe('none');
  });
});

describe('接続の表示', () => {
  it('応答があるだけで常時接続が無いときは LAN と出さない', () => {
    const r = describeConnection({ wsConnected: false, androidReachable: true, transport: 'lan' });
    expect(r.key).toBe('connecting');
    expect(r.short).toBe('接続中…');
  });

  it('常時接続があれば経路を、どちらも無ければ未接続を出す', () => {
    expect(describeConnection({ wsConnected: true, androidReachable: true, transport: 'lan' }).key).toBe('lan');
    expect(describeConnection({ wsConnected: true, androidReachable: false, transport: 'p2p' }).key).toBe('p2p');
    expect(describeConnection({ wsConnected: false, androidReachable: false, transport: null }).key).toBe('none');
  });
});
