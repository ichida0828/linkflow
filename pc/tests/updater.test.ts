import { describe, expect, it, vi } from 'vitest';
import path from 'node:path';
import { TransferActivity } from '../electron/transferActivity';
import {
  canSelfUpdate,
  UPDATE_CHECK_INTERVAL_MS,
  UPDATE_RETRY_INTERVAL_MS,
  UpdateManager,
  type UpdateBackend
} from '../electron/updater';

function setup(latest: string | null = '3.4.0') {
  const env = { now: 0, quiet: false, busy: false, auto: true, latest };
  const backend = {
    check: vi.fn(async () => env.latest),
    download: vi.fn(async (onProgress: (p: number) => void) => {
      onProgress(50.4);
    }),
    quitAndInstall: vi.fn()
  } satisfies UpdateBackend;
  const onReady = vi.fn();
  const manager = new UpdateManager({
    currentVersion: '3.3.0',
    backend,
    isAutoCheckEnabled: () => env.auto,
    isQuiet: () => env.quiet,
    isBusy: () => env.busy,
    onChanged: () => undefined,
    onReady,
    now: () => env.now
  });
  return { env, backend, onReady, manager };
}

describe('自動更新', () => {
  it('新しい版があれば裏でダウンロードし、1 回だけ知らせる', async () => {
    const { env, backend, onReady, manager } = setup();
    await manager.tick();
    expect(manager.getState()).toMatchObject({ phase: 'ready', version: '3.4.0' });
    expect(onReady).toHaveBeenCalledTimes(1);
    env.now = UPDATE_CHECK_INTERVAL_MS;
    await manager.tick();
    expect(backend.check).toHaveBeenCalledTimes(2);
    expect(backend.download).toHaveBeenCalledTimes(1);
    expect(onReady).toHaveBeenCalledTimes(1);
  });

  it('確認は 1 日 1 回。オフなら自動では確認しないが、手動では確認できる', async () => {
    const { env, backend, manager } = setup(null);
    await manager.tick();
    env.now = UPDATE_CHECK_INTERVAL_MS - 1;
    await manager.tick();
    expect(backend.check).toHaveBeenCalledTimes(1);
    env.auto = false;
    env.now = UPDATE_CHECK_INTERVAL_MS * 2;
    await manager.tick();
    expect(backend.check).toHaveBeenCalledTimes(1);
    expect((await manager.check()).phase).toBe('latest');
  });

  it('発表中・送受信中は確認も知らせも更新もせず、終わってから行う', async () => {
    const { env, backend, onReady, manager } = setup();
    env.quiet = true;
    await manager.tick();
    expect(backend.check).not.toHaveBeenCalled();
    // 手動の確認はできるが、お知らせは発表が終わるまで出さない
    await manager.check();
    expect(onReady).not.toHaveBeenCalled();
    expect(() => manager.install()).toThrow('発表モード中');
    env.quiet = false;
    env.busy = true;
    await manager.tick();
    expect(onReady).not.toHaveBeenCalled();
    expect(() => manager.install()).toThrow('送受信');
    env.busy = false;
    await manager.tick();
    expect(onReady).toHaveBeenCalledTimes(1);
    manager.install();
    expect(backend.quitAndInstall).toHaveBeenCalledTimes(1);
  });

  it('失敗したら 1 時間後に試し直す。壊れたファイルは更新に使わない', async () => {
    const { env, backend, manager } = setup();
    backend.download.mockRejectedValueOnce(Object.assign(new Error('x'), { code: 'ERR_CHECKSUM_MISMATCH' }));
    await manager.tick();
    expect(manager.getState().phase).toBe('error');
    expect(manager.getState().message).toContain('壊れて');
    expect(() => manager.install()).toThrow();
    env.now = UPDATE_RETRY_INTERVAL_MS;
    await manager.tick();
    expect(manager.getState().phase).toBe('ready');
  });

  it('準備できたあとの確認に失敗しても、更新できる状態を保つ', async () => {
    const { backend, manager } = setup();
    await manager.check();
    backend.check.mockRejectedValueOnce(new Error('offline'));
    await manager.check();
    expect(manager.getState()).toMatchObject({ phase: 'ready', version: '3.4.0' });
  });

  it('同時に押しても確認は 1 回だけ', async () => {
    const { backend, manager } = setup();
    await Promise.all([manager.check(), manager.check()]);
    expect(backend.check).toHaveBeenCalledTimes(1);
  });

  it('機能を持たない版・ソースから起動したとき・設定ファイルがないときは動かさない', () => {
    const exists = (p: string) => p === path.join('res', 'app-update.yml');
    expect(canSelfUpdate(true, true, 'res', exists)).toBe(true);
    expect(canSelfUpdate(false, true, 'res', exists)).toBe(false);
    expect(canSelfUpdate(true, false, 'res', exists)).toBe(false);
    expect(canSelfUpdate(true, true, 'other', exists)).toBe(false);
  });
});

describe('送受信中の判定', () => {
  it('失敗しても、終わったら元に戻る', async () => {
    const activity = new TransferActivity();
    const failing = activity.run(async () => {
      throw new Error('x');
    });
    expect(activity.isBusy()).toBe(true);
    await expect(failing).rejects.toThrow('x');
    expect(activity.isBusy()).toBe(false);
  });
});
