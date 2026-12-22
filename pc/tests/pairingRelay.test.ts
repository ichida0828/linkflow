import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { canUsePairingRelay, PairingRelayManager } from '../electron/pairingRelay';
import { decodePairingUri, encodePairingUri, type PairingQrPayload } from '../electron/protocol';
import { buildRelayWsUrl } from '../electron/relayTunnel';
import { isLoopbackAddress } from '../electron/server';

function fakeFactory() {
  const tunnels: { options: Record<string, unknown>; start: ReturnType<typeof vi.fn>; stop: ReturnType<typeof vi.fn> }[] = [];
  const factory = (options: unknown) => {
    const t = { options: options as Record<string, unknown>, start: vi.fn(), stop: vi.fn() };
    tunnels.push(t);
    return t;
  };
  return { tunnels, factory };
}

const params = (expiresAt: number) => ({
  relayUrl: 'https://relay.example.com',
  pairToken: 'a'.repeat(64),
  expiresAt,
  localPcPort: () => 1234,
  pcCertFingerprint: () => 'fp'
});

describe('buildRelayWsUrl purpose', () => {
  it('purpose=pair のときだけ URL に付く', () => {
    expect(buildRelayWsUrl('https://r.example.com', 'room1')).toBe('wss://r.example.com/ws?room=room1&role=pc');
    expect(buildRelayWsUrl('https://r.example.com', 'room1', 'pair')).toBe(
      'wss://r.example.com/ws?room=room1&role=pc&purpose=pair'
    );
  });
});

describe('isLoopbackAddress', () => {
  it('ループバックだけ true', () => {
    expect(isLoopbackAddress('127.0.0.1')).toBe(true);
    expect(isLoopbackAddress('::1')).toBe(true);
    expect(isLoopbackAddress('::ffff:127.0.0.1')).toBe(true);
    expect(isLoopbackAddress('192.168.1.5')).toBe(false);
    expect(isLoopbackAddress('::ffff:192.168.1.5')).toBe(false);
    expect(isLoopbackAddress(undefined)).toBe(false);
  });
});

describe('canUsePairingRelay', () => {
  it('有効な URL かつ中継有効のときだけ true', () => {
    expect(canUsePairingRelay({ relayEnabled: true, relayUrl: 'https://r.example.com' })).toBe(true);
    expect(canUsePairingRelay({ relayEnabled: false, relayUrl: 'https://r.example.com' })).toBe(false);
    expect(canUsePairingRelay({ relayEnabled: true, relayUrl: '' })).toBe(false);
    expect(canUsePairingRelay({ relayEnabled: true, relayUrl: 'not a url' })).toBe(false);
  });
});

describe('PairingRelayManager', () => {
  beforeEach(() => vi.useFakeTimers());
  afterEach(() => vi.useRealTimers());

  it('pairToken で purpose=pair のトンネルを 1 つ起動する', () => {
    const { tunnels, factory } = fakeFactory();
    const m = new PairingRelayManager(factory as never);
    expect(m.start(params(Date.now() + 60_000))).toBe(true);
    expect(tunnels).toHaveLength(1);
    expect(tunnels[0].options.purpose).toBe('pair');
    expect(tunnels[0].options.authToken).toBe('a'.repeat(64));
    expect(tunnels[0].start).toHaveBeenCalledOnce();
    expect(m.isActive()).toBe(true);
  });

  it('新しい QR で前の待機を止めて作り直す', () => {
    const { tunnels, factory } = fakeFactory();
    const m = new PairingRelayManager(factory as never);
    m.start(params(Date.now() + 60_000));
    m.start(params(Date.now() + 60_000));
    expect(tunnels).toHaveLength(2);
    expect(tunnels[0].stop).toHaveBeenCalledOnce();
    expect(tunnels[1].stop).not.toHaveBeenCalled();
  });

  it('stop() で閉じ、2 回呼んでも 1 回だけ止める', () => {
    const { tunnels, factory } = fakeFactory();
    const m = new PairingRelayManager(factory as never);
    m.start(params(Date.now() + 60_000));
    m.stop();
    m.stop();
    expect(tunnels[0].stop).toHaveBeenCalledOnce();
    expect(m.isActive()).toBe(false);
  });

  it('期限が切れたら自動で止まる', () => {
    const { tunnels, factory } = fakeFactory();
    const m = new PairingRelayManager(factory as never);
    m.start(params(Date.now() + 5_000));
    vi.advanceTimersByTime(4_999);
    expect(tunnels[0].stop).not.toHaveBeenCalled();
    vi.advanceTimersByTime(2);
    expect(tunnels[0].stop).toHaveBeenCalledOnce();
    expect(m.isActive()).toBe(false);
  });

  it('stopSoon() は返事が届くまで待ってから止める', () => {
    const { tunnels, factory } = fakeFactory();
    const m = new PairingRelayManager(factory as never);
    m.start(params(Date.now() + 60_000));
    m.stopSoon(10_000);
    expect(tunnels[0].stop).not.toHaveBeenCalled();
    expect(m.isActive()).toBe(true);
    vi.advanceTimersByTime(10_001);
    expect(tunnels[0].stop).toHaveBeenCalledOnce();
    expect(m.isActive()).toBe(false);
    // 元の期限のタイマーで二重に止めない
    vi.advanceTimersByTime(60_000);
    expect(tunnels[0].stop).toHaveBeenCalledOnce();
  });

  it('stopSoon() の待ち中に新しい QR が出たら、新しい待機は止めない', () => {
    const { tunnels, factory } = fakeFactory();
    const m = new PairingRelayManager(factory as never);
    m.start(params(Date.now() + 60_000));
    m.stopSoon(10_000);
    m.start(params(Date.now() + 60_000));
    vi.advanceTimersByTime(10_001);
    expect(tunnels[0].stop).toHaveBeenCalledOnce();
    expect(tunnels[1].stop).not.toHaveBeenCalled();
    expect(m.isActive()).toBe(true);
  });

  it('すでに期限切れなら起動しない', () => {
    const { tunnels, factory } = fakeFactory();
    const m = new PairingRelayManager(factory as never);
    expect(m.start(params(Date.now() - 1))).toBe(false);
    expect(tunnels).toHaveLength(0);
  });
});

describe('QR の relayPair', () => {
  const base: PairingQrPayload = {
    v: 1,
    pcId: 'pc',
    pcName: 'PC',
    hosts: ['192.168.1.2'],
    port: 8443,
    pairToken: 'b'.repeat(64),
    certFingerprint: 'b'.repeat(64),
    relayUrl: 'https://r.example.com'
  };
  it('relayPair: true は往復で残り、付けないときは出ない', () => {
    expect(decodePairingUri(encodePairingUri({ ...base, relayPair: true })).relayPair).toBe(true);
    expect('relayPair' in decodePairingUri(encodePairingUri(base))).toBe(false);
  });
});
