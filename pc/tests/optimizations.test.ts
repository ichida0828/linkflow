import { EventEmitter } from 'node:events';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { PassThrough } from 'node:stream';
import { describe, expect, it, vi } from 'vitest';
import { WebSocket } from 'ws';
import {
  ClipboardSyncManager,
  formatsIndicateImage,
  resolveClipboardPollIntervalMs,
  shouldRunClipboardPolling,
  type ClipboardAdapter
} from '../electron/clipboardSync';
import { PcScreenStreamer } from '../electron/pcScreenStreamer';
import {
  DiscoveryManager,
  GATEWAY_CACHE_TTL_MS,
  KNOCK_INTERVAL_MAX_BACKOFF_MS,
  KNOCK_INTERVAL_MS,
  KNOCK_INTERVAL_WS_CONNECTED_MS,
  resolveNextKnockIntervalMs,
  shouldRedetectGateway
} from '../electron/discovery';
import {
  PhoneClipboardWatcher,
  type PhoneClipboardSessionLike
} from '../electron/phoneClipboardWatcher';
import { LruCache, mapWithConcurrency, mergeAddedPhoto } from '../electron/photoThumbCache';
import { PowerShellRemoteInputRunner, type RemoteWorkerProcessLike } from '../electron/remoteControl';
import { createDefaultAppSettings, SecurityManager } from '../electron/security';
import { LinkFlowServer } from '../electron/server';
import { TransferManager } from '../electron/transfer';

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

describe('PcScreenStreamer: 静止フレームの重複スキップ', () => {
  it('同一フレーム連続時は再送信をスキップし、変化・新規購読者追加・リセット時は即時送信する', async () => {
    const waitFor = (pred: () => boolean, timeoutMs = 1500) =>
      new Promise<void>((resolve, reject) => {
        const start = Date.now();
        const t = setInterval(() => {
          if (pred()) {
            clearInterval(t);
            resolve();
          } else if (Date.now() - start > timeoutMs) {
            clearInterval(t);
            reject(new Error('timeout waiting for streamer condition'));
          }
        }, 10);
      });

    const frames = [
      Buffer.from([0xff, 0xd8, 0x01, 0xff, 0xd9]),
      Buffer.from([0xff, 0xd8, 0x01, 0xff, 0xd9]),
      Buffer.from([0xff, 0xd8, 0x01, 0xff, 0xd9]),
      Buffer.from([0xff, 0xd8, 0x02, 0xff, 0xd9]),
      Buffer.from([0xff, 0xd8, 0x02, 0xff, 0xd9]),
      Buffer.from([0xff, 0xd8, 0x02, 0xff, 0xd9])
    ];
    let captureCount = 0;
    const emitted: Buffer[] = [];
    const streamer = new PcScreenStreamer({
      initialQuality: 'normal',
      captureProvider: async () => {
        const buf = frames[Math.min(captureCount, frames.length - 1)];
        captureCount++;
        return { width: 1280, height: 720, jpegBuffer: buf };
      },
      onFrame: (packed) => {
        emitted.push(packed);
      }
    });

    try {
      streamer.setSubscriberCount(1);
      // 3 回キャプチャされるまで待つ（同一フレーム 3 回 -> 送出は 1 回だけ）
      await waitFor(() => captureCount >= 3);
      expect(emitted).toHaveLength(1);

      // 4 回目の異なるフレームで 2 回目が送出される
      await waitFor(() => captureCount >= 4 && emitted.length >= 2);
      expect(emitted).toHaveLength(2);

      // 5 回目は同じフレームなのでスキップ -> 新規購読者追加時は同一フレームでも即再送出される
      await waitFor(() => captureCount >= 5);
      expect(emitted).toHaveLength(2);
      streamer.setSubscriberCount(2);
      await waitFor(() => emitted.length >= 3);
      expect(emitted).toHaveLength(3);

      // resetFrameCache() 後も同一フレームを再送出する
      streamer.resetFrameCache();
      await waitFor(() => emitted.length >= 4);
      expect(emitted).toHaveLength(4);
    } finally {
      streamer.stop();
    }
  });
});

describe('shouldRunClipboardPolling と未接続停止・再開時の再送防止', () => {
  it('スリープ中・無効・未接続時は false、すべて満たすときだけ true を返す', () => {
    expect(
      shouldRunClipboardPolling({ clipboardSyncEnabled: true, isConnected: true, isSuspended: false })
    ).toBe(true);
    expect(
      shouldRunClipboardPolling({ clipboardSyncEnabled: true, isConnected: false, isSuspended: false })
    ).toBe(false);
    expect(
      shouldRunClipboardPolling({ clipboardSyncEnabled: false, isConnected: true, isSuspended: false })
    ).toBe(false);
    expect(
      shouldRunClipboardPolling({ clipboardSyncEnabled: true, isConnected: true, isSuspended: true })
    ).toBe(false);
  });

  it('stop() 中に変化したクリップボード内容は start() 時にベースライン化され誤送信されない', async () => {
    let text = 'initial';
    const sent: string[] = [];
    const settings = { ...createDefaultAppSettings(), clipboardSyncEnabled: true };
    const adapter: ClipboardAdapter = {
      readText: () => text,
      writeText: () => undefined,
      readImagePng: () => null,
      writeImagePng: () => undefined,
      hasImage: () => false
    };
    const manager = new ClipboardSyncManager(
      {
        getSettings: () => settings,
        isMetered: () => false,
        sendTextToAndroid: async (t) => {
          sent.push(t);
          return true;
        },
        sendImageToAndroid: async () => true
      },
      { adapter, pollIntervalMs: 25 }
    );

    expect(manager.isRunning()).toBe(false);
    manager.start();
    expect(manager.isRunning()).toBe(true);
    manager.stop();
    expect(manager.isRunning()).toBe(false);

    // 未接続中に PC でコピーした内容は、接続再開時のベースラインになって送られない
    text = 'copied-while-offline';
    manager.start();
    expect(manager.isRunning()).toBe(true);
    await new Promise((r) => setTimeout(r, 70));
    expect(sent).toEqual([]);

    // 再開後にコピーした内容は送信される
    text = 'copied-after-reconnect';
    await new Promise((r) => setTimeout(r, 70));
    expect(sent).toEqual(['copied-after-reconnect']);
    manager.stop();
  });
});

describe('DiscoveryManager: pause() と resume()', () => {
  it('pause() で探索を止め resume() で即座にノック再開できる', async () => {
    let knocks = 0;
    const security = {
      getSettings: () => ({ relayEnabled: true, relayUrl: '' }),
      getPairedDevice: () => ({
        deviceId: 'dev-1',
        deviceName: 'Test Phone',
        androidPort: 51821,
        androidCertFingerprint: 'a'.repeat(64),
        lastLanIp: '192.168.1.101',
        authToken: 'b'.repeat(64),
        pairedAt: 1000
      })
    };
    const fakeClient = {
      knock: async () => {
        knocks++;
        return { ok: false };
      }
    };
    const dm = new DiscoveryManager(
      security as never,
      () => fakeClient as never,
      {},
      { gatewayDetector: async () => null }
    );
    dm['running'] = true;
    dm.pause();
    dm.kick();
    expect(knocks).toBe(0);

    dm.resume();
    await new Promise((r) => setTimeout(r, 30));
    expect(knocks).toBeGreaterThanOrEqual(1);
    dm.stop();
  });
});

describe('mergeAddedPhoto: 新着 1 枚差分追加', () => {
  it('先頭へ追加し、同一 id の重複を除き、上限件数で切り詰める', () => {
    const initial = [
      { id: '3', name: 'three' },
      { id: '2', name: 'two' },
      { id: '1', name: 'one' }
    ];
    // 新規追加で先頭に入り、3件上限に収まる
    const addedNew = mergeAddedPhoto(initial, { id: '4', name: 'four' }, 3);
    expect(addedNew.map((p) => p.id)).toEqual(['4', '3', '2']);

    // 既存 id の更新は重複させずに先頭へ移動する
    const updatedExisting = mergeAddedPhoto(initial, { id: '2', name: 'two-updated' }, 24);
    expect(updatedExisting).toEqual([
      { id: '2', name: 'two-updated' },
      { id: '3', name: 'three' },
      { id: '1', name: 'one' }
    ]);
  });
});

describe('バッテリー最適化: 電源・ロック・通信間隔連動', () => {
  it('shouldRunClipboardPolling は画面ロック時に false となり、resolveClipboardPollIntervalMs は電源/無操作で切り替わる', () => {
    expect(
      shouldRunClipboardPolling({
        clipboardSyncEnabled: true,
        isConnected: true,
        isSuspended: false,
        isScreenLocked: true
      })
    ).toBe(false);
    expect(
      shouldRunClipboardPolling({
        clipboardSyncEnabled: true,
        isConnected: true,
        isSuspended: false,
        isScreenLocked: false
      })
    ).toBe(true);

    expect(
      resolveClipboardPollIntervalMs({ baseIntervalMs: 500, onBattery: false, idleTimeSec: 10 })
    ).toBe(500);
    expect(
      resolveClipboardPollIntervalMs({ baseIntervalMs: 500, onBattery: true, idleTimeSec: 10 })
    ).toBe(1500);
    expect(
      resolveClipboardPollIntervalMs({ baseIntervalMs: 500, onBattery: false, idleTimeSec: 60 })
    ).toBe(3000);
    expect(
      resolveClipboardPollIntervalMs({ baseIntervalMs: 500, onBattery: true, idleTimeSec: 90 })
    ).toBe(3000);
  });

  it('ClipboardSyncManager は動的間隔コールバックと refreshSchedule() に従って間隔を切り替える', async () => {
    const adapter: ClipboardAdapter = {
      readText: () => '',
      writeText: () => undefined,
      readImagePng: () => null,
      writeImagePng: () => undefined,
      hasImage: () => false
    };
    let dynamicMs = 150;
    const settings = { ...createDefaultAppSettings(), clipboardSyncEnabled: true };
    const manager = new ClipboardSyncManager(
      {
        getSettings: () => settings,
        isMetered: () => false,
        sendTextToAndroid: async () => true,
        sendImageToAndroid: async () => true
      },
      {
        adapter,
        pollIntervalMs: 25,
        getPollIntervalMs: () => dynamicMs
      }
    );

    const pollSpy = vi.spyOn(manager, 'pollOnce');
    manager.start();
    await new Promise((r) => setTimeout(r, 40));
    expect(pollSpy).toHaveBeenCalledTimes(0);

    dynamicMs = 20;
    manager.refreshSchedule();
    await new Promise((r) => setTimeout(r, 45));
    expect(pollSpy.mock.calls.length).toBeGreaterThanOrEqual(1);
    manager.stop();
  });

  it('resolveNextKnockIntervalMs と DiscoveryManager は未接続時に指数バックオフし、成功や kick() でリセットする', async () => {
    expect(
      resolveNextKnockIntervalMs({ isWsConnected: false, consecutiveFailures: 0, onBattery: false })
    ).toBe(KNOCK_INTERVAL_MS);
    expect(
      resolveNextKnockIntervalMs({ isWsConnected: false, consecutiveFailures: 1, onBattery: false })
    ).toBe(30_000);
    expect(
      resolveNextKnockIntervalMs({ isWsConnected: false, consecutiveFailures: 2, onBattery: false })
    ).toBe(60_000);
    expect(
      resolveNextKnockIntervalMs({ isWsConnected: false, consecutiveFailures: 5, onBattery: false })
    ).toBe(KNOCK_INTERVAL_MAX_BACKOFF_MS);
    expect(
      resolveNextKnockIntervalMs({ isWsConnected: false, consecutiveFailures: 0, onBattery: true })
    ).toBe(30_000);
    expect(
      resolveNextKnockIntervalMs({ isWsConnected: true, consecutiveFailures: 3, onBattery: false })
    ).toBe(KNOCK_INTERVAL_WS_CONNECTED_MS);
    expect(
      resolveNextKnockIntervalMs({ isWsConnected: true, consecutiveFailures: 0, onBattery: true })
    ).toBe(KNOCK_INTERVAL_MAX_BACKOFF_MS);

    let shouldSucceed = false;
    const security = {
      getSettings: () => ({ relayEnabled: true, relayUrl: '' }),
      getPairedDevice: () => ({
        deviceId: 'dev-1',
        deviceName: 'Test Phone',
        androidPort: 51821,
        androidCertFingerprint: 'a'.repeat(64),
        lastLanIp: '192.168.1.101',
        authToken: 'b'.repeat(64),
        pairedAt: 1000
      })
    };
    const dm = new DiscoveryManager(
      security as never,
      () =>
        ({
          knock: async () => ({ ok: shouldSucceed })
        }) as never,
      {},
      { gatewayDetector: async () => null }
    );

    await dm.knockOnce();
    expect(dm.getCurrentKnockIntervalMs()).toBe(30_000);
    await dm.knockOnce();
    expect(dm.getCurrentKnockIntervalMs()).toBe(60_000);

    shouldSucceed = true;
    await dm.knockOnce();
    expect(dm.getCurrentKnockIntervalMs()).toBe(KNOCK_INTERVAL_MS);

    shouldSucceed = false;
    await dm.knockOnce();
    expect(dm.getCurrentKnockIntervalMs()).toBe(30_000);
    dm['running'] = true;
    dm.kick();
    expect(dm.getCurrentKnockIntervalMs()).toBe(KNOCK_INTERVAL_MS);
    await new Promise((r) => setTimeout(r, 20));
    dm.stop();
  });

  it('PhoneClipboardWatcher は ADB 接続中に定期タイマーを止め、切断イベントでのみ再確認を予約する', async () => {
    let latestDisconnect: ((reason: string) => void) | undefined;
    let resolveTargetCount = 0;
    let connected = false;
    const watcher = new PhoneClipboardWatcher({
      isEnabled: () => true,
      resolveTarget: async () => {
        resolveTargetCount++;
        return { serial: '192.168.1.24:5555', adbCommand: 'adb', scrcpyServerPath: 'server' };
      },
      onText: () => undefined,
      checkIntervalMs: 100,
      maxCheckIntervalMs: 400,
      createSession: (opts) => {
        latestDisconnect = opts.onDisconnected;
        return {
          connect: async () => {
            connected = true;
          },
          disconnect: async () => {
            connected = false;
          },
          isConnected: () => connected
        };
      }
    });

    watcher['stopped'] = false;
    await watcher.check();
    expect(watcher.isActive()).toBe(true);
    expect(watcher['timer']).toBeNull();
    const callsAtConnect = resolveTargetCount;

    // 接続維持中はタイマーで resolveTarget が再呼び出しされない
    await new Promise((r) => setTimeout(r, 150));
    expect(resolveTargetCount).toBe(callsAtConnect);

    // 切断コールバックで再確認タイマーが予約され、再接続が走る
    connected = false;
    latestDisconnect?.('device_disconnected');
    expect(watcher['timer']).not.toBeNull();
    await new Promise((r) => setTimeout(r, 140));
    expect(resolveTargetCount).toBeGreaterThan(callsAtConnect);
    await watcher.stop();
  });

  it('LinkFlowServer は未接続時 keepaliveTimer を止め、接続中の直近通信では重複 ping を送らない', async () => {
    const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'linkflow-keepalive-test-'));
    try {
      const security = new SecurityManager({
        storageDir: path.join(tmpDir, 'store'),
        defaultSettings: {
          photosDir: path.join(tmpDir, 'photos'),
          downloadsDir: path.join(tmpDir, 'downloads')
        }
      });
      const authToken = 'c'.repeat(64);
      security.savePairedDevice({
        deviceId: 'dev-keepalive',
        deviceName: 'Test Phone',
        androidPort: 51821,
        androidCertFingerprint: 'd'.repeat(64),
        lastLanIp: '127.0.0.1',
        authToken,
        pairedAt: Date.now()
      });
      const transfer = new TransferManager(() => security.getSettings());
      const server = new LinkFlowServer({
        port: 0,
        keepaliveIntervalMs: 60,
        security,
        transfer
      });

      const port = await server.start();
      try {
        // 0 クライアント時は keepaliveTimer を回さない
        expect(server['keepaliveTimer']).toBeNull();

        const pingsReceived: number[] = [];
        const ws = new WebSocket(`wss://127.0.0.1:${port}/ws`, {
          headers: { Authorization: `Bearer ${authToken}` },
          rejectUnauthorized: false
        });
        await new Promise<void>((resolve, reject) => {
          ws.once('open', () => resolve());
          ws.once('error', reject);
        });
        ws.on('message', (data) => {
          const parsed = JSON.parse(data.toString('utf8')) as { type?: string };
          if (parsed.type === 'ping') {
            pingsReceived.push(Date.now());
          }
        });

        expect(server['keepaliveTimer']).not.toBeNull();

        // 直近でアプリ送信が続いている間（45ms 間隔で送信）は 1 回目の keepalive 発火でも ping を省く
        await new Promise((r) => setTimeout(r, 35));
        server.sendWsFindPhone('stop');
        await new Promise((r) => setTimeout(r, 40));
        expect(pingsReceived).toHaveLength(0);

        // 無通信のまま次の間隔を超えると ping が送られる
        await new Promise((r) => setTimeout(r, 90));
        expect(pingsReceived.length).toBeGreaterThanOrEqual(1);

        // ping に期限までに答えがなければ、サーバーから切って切断を知らせる
        const disconnected = new Promise<string | undefined>((resolve) => {
          server['callbacks'].onWsDisconnected = resolve;
        });
        const serverWs = [...server['activeSockets']][0];
        server['socketKeepalive'].get(serverWs)!.pingSentAt = Date.now() - 60_000;
        expect(await disconnected).toBe('dev-keepalive');
        expect(server.hasActiveWsClientFor('dev-keepalive')).toBe(false);
        expect(server['keepaliveTimer']).toBeNull();
      } finally {
        await server.stop();
      }
    } finally {
      fs.rmSync(tmpDir, { recursive: true, force: true });
    }
  });
});
