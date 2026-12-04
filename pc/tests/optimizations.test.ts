import { EventEmitter } from 'node:events';
import { PassThrough } from 'node:stream';
import { describe, expect, it, vi } from 'vitest';
import { ClipboardSyncManager, formatsIndicateImage, type ClipboardAdapter } from '../electron/clipboardSync';
import {
  DiscoveryManager,
  GATEWAY_CACHE_TTL_MS,
  shouldRedetectGateway
} from '../electron/discovery';
import {
  PhoneClipboardWatcher,
  type PhoneClipboardSessionLike
} from '../electron/phoneClipboardWatcher';
import { LruCache, mapWithConcurrency } from '../electron/photoThumbCache';
import { PowerShellRemoteInputRunner, type RemoteWorkerProcessLike } from '../electron/remoteControl';
import { createDefaultAppSettings } from '../electron/security';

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
      getSettings: () => ({ relayEnabled: true, relayUrl: '' }),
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

describe('ClipboardSyncManager: 指紋ベースの遅延 PNG エンコードとベースライン同期', () => {
  it('同じ画像指紋の間は toPng() を再実行せず、指紋変化時のみ PNG 化する', async () => {
    let nowMs = 0;
    let fp = 'fp-a';
    let pngPayload = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x01]);
    let toPngCalls = 0;
    let snapshotCalls = 0;
    const sentImages: Buffer[] = [];
    const settings = { ...createDefaultAppSettings(), clipboardSyncEnabled: true };

    const adapter: ClipboardAdapter = {
      readText: () => '',
      writeText: () => undefined,
      readImagePng: () => null,
      writeImagePng: () => undefined,
      hasImage: () => true,
      readImageSnapshot: () => {
        snapshotCalls++;
        return {
          fingerprint: fp,
          toPng: () => {
            toPngCalls++;
            return pngPayload;
          }
        };
      }
    };

    const manager = new ClipboardSyncManager(
      {
        getSettings: () => settings,
        isMetered: () => false,
        sendTextToAndroid: async () => true,
        sendImageToAndroid: async (buf) => {
          sentImages.push(buf);
          return true;
        }
      },
      {
        adapter,
        now: () => nowMs,
        imageRecheckIntervalMs: 1500,
        makeImagePreviewDataUrl: () => undefined
      }
    );

    // 1 回目の検出で 1 度だけ toPng が呼ばれる
    nowMs = 1000;
    await manager.pollOnce();
    expect(toPngCalls).toBe(1);
    expect(sentImages).toHaveLength(1);
    expect(snapshotCalls).toBe(1);

    // imageRecheckIntervalMs 未満 (500ms 経過) はスナップショット取得自体を間引く
    nowMs = 1500;
    await manager.pollOnce();
    expect(snapshotCalls).toBe(1);
    expect(toPngCalls).toBe(1);

    // 1500ms 以上経過して再確認しても指紋が同じなら toPng() は呼ばれない
    nowMs = 3000;
    await manager.pollOnce();
    expect(snapshotCalls).toBe(2);
    expect(toPngCalls).toBe(1);
    expect(sentImages).toHaveLength(1);

    // syncCurrentImageBaseline() 後は指紋を先に合わせるため、直後の pollOnce でも送信しない
    fp = 'fp-b';
    pngPayload = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x02]);
    nowMs = 3200;
    manager.syncCurrentImageBaseline();
    nowMs = 5000;
    await manager.pollOnce();
    expect(toPngCalls).toBe(1);
    expect(sentImages).toHaveLength(1);

    // 指紋がさらに変わったら新しく 1 回だけ toPng() が走る
    fp = 'fp-c';
    pngPayload = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x03]);
    nowMs = 7000;
    await manager.pollOnce();
    expect(toPngCalls).toBe(2);
    expect(sentImages).toHaveLength(2);
  });
});

describe('PhoneClipboardWatcher: 未接続時の指数バックオフ', () => {
  class FakeSession implements PhoneClipboardSessionLike {
    connected = false;
    async connect(): Promise<unknown> {
      this.connected = true;
      return {};
    }
    async disconnect(): Promise<void> {
      this.connected = false;
    }
    isConnected(): boolean {
      return this.connected;
    }
  }

  it('ADB 端末未検出時に確認間隔が倍増し、接続成立で初期間隔に戻る', async () => {
    let hasDevice = false;
    const watcher = new PhoneClipboardWatcher({
      isEnabled: () => true,
      resolveTarget: async () =>
        hasDevice
          ? { serial: '192.168.1.24:5555', adbCommand: 'adb', scrcpyServerPath: 'server' }
          : null,
      onText: () => undefined,
      checkIntervalMs: 1000,
      maxCheckIntervalMs: 8000,
      createSession: () => new FakeSession()
    });

    watcher.start();
    await new Promise((r) => setTimeout(r, 0));
    expect(watcher.getCurrentCheckIntervalMs()).toBe(2000);

    await watcher.check(true);
    expect(watcher.getCurrentCheckIntervalMs()).toBe(4000);

    await watcher.check(true);
    expect(watcher.getCurrentCheckIntervalMs()).toBe(8000);

    await watcher.check(true);
    expect(watcher.getCurrentCheckIntervalMs()).toBe(8000);

    hasDevice = true;
    await watcher.check();
    expect(watcher.isActive()).toBe(true);
    expect(watcher.getCurrentCheckIntervalMs()).toBe(1000);

    await watcher.stop();
  });
});

describe('PowerShellRemoteInputRunner: アイドル自動終了と再起動', () => {
  it('無操作で自動終了した後、次の入力で透過的に再起動する', async () => {
    let spawnCount = 0;
    const runner = new PowerShellRemoteInputRunner({
      platform: 'win32',
      idleTimeoutMs: 40,
      spawnRunner: () => {
        spawnCount++;
        const ee = new EventEmitter();
        const stdout = new PassThrough();
        let killed = false;
        const proc: RemoteWorkerProcessLike = {
          get killed() {
            return killed;
          },
          stdin: {
            writable: true,
            write: (chunk: string) => {
              for (const line of chunk.split(/\r?\n/)) {
                const trimmed = line.trim();
                if (!trimmed) continue;
                const [seq, action] = trimmed.split('\t');
                if (action === '__exit__') {
                  killed = true;
                  setTimeout(() => {
                    stdout.end();
                    ee.emit('exit', 0, null);
                  }, 5);
                } else {
                  stdout.write(`OK\t${seq}\n`);
                }
              }
              return true;
            },
            end: () => undefined
          },
          stdout,
          kill: () => {
            killed = true;
            ee.emit('exit', 0, null);
            return true;
          },
          on: (event, listener) => {
            ee.on(event, listener);
            return proc;
          },
          once: (event, listener) => {
            ee.once(event, listener);
            return proc;
          }
        };
        setTimeout(() => stdout.write('READY\n'), 5);
        return proc;
      }
    });

    await runner.execute({ action: 'mouse_click', button: 'left', doubleClick: false });
    expect(spawnCount).toBe(1);

    // idleTimeoutMs 経過後に自動終了するのを待つ
    await new Promise((r) => setTimeout(r, 90));

    // 次のコマンドで再起動して正常実行できる
    await runner.execute({ action: 'mouse_click', button: 'right', doubleClick: false });
    expect(spawnCount).toBe(2);

    await runner.shutdown();
  });
});

describe('DiscoveryManager: 同一状態での重複通知スキップ', () => {
  it('状態が変わらない 2 回目以降の knockOnce() では onStatusChanged を発火しない', async () => {
    const changes: number[] = [];
    const security = {
      getSettings: () => ({ relayEnabled: true, relayUrl: '' }),
      getPairedDevice: () => null
    };
    const dm = new DiscoveryManager(
      security as never,
      () => null,
      { onStatusChanged: () => changes.push(Date.now()) },
      { gatewayDetector: async () => '192.168.43.1' }
    );

    await dm.knockOnce();
    await dm.knockOnce();
    await dm.knockOnce();
    expect(changes).toHaveLength(1);
  });
});
