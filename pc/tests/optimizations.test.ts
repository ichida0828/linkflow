import { describe, expect, it, vi } from 'vitest';
import { formatsIndicateImage } from '../electron/clipboardSync';
import {
  DiscoveryManager,
  GATEWAY_CACHE_TTL_MS,
  shouldRedetectGateway
} from '../electron/discovery';
import { LruCache, mapWithConcurrency } from '../electron/photoThumbCache';

describe('shouldRedetectGateway', () => {
  const base = { lastDetectedAt: 1000, lastIpKey: 'a', currentIpKey: 'a', now: 2000 };
  it('未検出なら再検出する', () => {
    expect(shouldRedetectGateway({ ...base, lastDetectedAt: null, lastIpKey: null })).toBe(true);
  });
  it('IP 集合が同じで TTL 内ならキャッシュを使う', () => {
    expect(shouldRedetectGateway(base)).toBe(false);
  });
  it('IP 集合が変わったら再検出する', () => {
    expect(shouldRedetectGateway({ ...base, currentIpKey: 'b' })).toBe(true);
  });
  it('5 分経過したら再検出する', () => {
    expect(shouldRedetectGateway({ ...base, now: 1000 + GATEWAY_CACHE_TTL_MS })).toBe(true);
    expect(shouldRedetectGateway({ ...base, now: 1000 + GATEWAY_CACHE_TTL_MS - 1 })).toBe(false);
  });
});

describe('DiscoveryManager: ゲートウェイキャッシュ', () => {
  it('knock を繰り返しても検出は 1 回だけ（IP 不変・TTL 内）', async () => {
    const detector = vi.fn(async () => '192.168.43.1');
    const security = {
      getSettings: () => ({ manualTailscaleIp: '' }),
      getPairedDevice: () => null
    };
    const dm = new DiscoveryManager(security as never, () => null, {}, { gatewayDetector: detector });
    await dm.knockOnce();
    await dm.knockOnce();
    await dm.knockOnce();
    expect(detector).toHaveBeenCalledTimes(1);
  });
});

describe('LruCache', () => {
  it('上限を超えると最も古い参照のものから捨てる', () => {
    const c = new LruCache<number>(2);
    c.set('a', 1);
    c.set('b', 2);
    c.get('a');
    c.set('c', 3);
    expect(c.get('b')).toBeUndefined();
    expect(c.get('a')).toBe(1);
    expect(c.get('c')).toBe(3);
    c.clear();
    expect(c.size).toBe(0);
  });
});

describe('mapWithConcurrency', () => {
  it('同時実行数を制限し、結果は入力順で返す', async () => {
    let running = 0;
    let peak = 0;
    const out = await mapWithConcurrency([1, 2, 3, 4, 5, 6, 7, 8, 9], 4, async (n) => {
      running++;
      peak = Math.max(peak, running);
      await new Promise((r) => setTimeout(r, 5));
      running--;
      return n * 2;
    });
    expect(peak).toBe(4);
    expect(out).toEqual([2, 4, 6, 8, 10, 12, 14, 16, 18]);
  });
  it('空配列でも動く', async () => {
    expect(await mapWithConcurrency([], 4, async (n: number) => n)).toEqual([]);
  });
});

describe('formatsIndicateImage', () => {
  it('image/ 形式があれば true、無ければ false、空なら安全側で true', () => {
    expect(formatsIndicateImage(['text/plain', 'image/png'])).toBe(true);
    expect(formatsIndicateImage(['text/plain', 'text/html'])).toBe(false);
    expect(formatsIndicateImage([])).toBe(true);
  });
});
