import fs from 'node:fs';
import https from 'node:https';
import os from 'node:os';
import path from 'node:path';
import { afterEach, describe, expect, it } from 'vitest';
import { WebSocket } from 'ws';
import { DeviceSession, type DeviceSessionHooks } from '../electron/deviceSession';
import { DiscoveryManager } from '../electron/discovery';
import { filterPhysicalAdbDevices, pickPreferredAdbSerial } from '../electron/apkInstaller';
import { RELAY_VIRTUAL_HOST } from '../electron/client';
import { NotificationMirrorManager } from '../electron/phase2Features';
import { hashClipboardText } from '../electron/protocol';
import {
  generateSelfSignedCert,
  MAX_PAIRED_DEVICES,
  PairedDeviceLimitError,
  SecurityManager
} from '../electron/security';
import { LinkFlowServer, type LinkFlowServerCallbacks } from '../electron/server';
import { TransferManager } from '../electron/transfer';
import type { PairedDeviceInfo } from '../electron/types';

function createTempDir(prefix: string): string {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

function makeDevice(n: number, overrides: Partial<PairedDeviceInfo> = {}): PairedDeviceInfo {
  return {
    deviceId: `device-${n}`,
    deviceName: `Phone ${n}`,
    androidPort: 51821,
    androidCertFingerprint: generateSelfSignedCert(`android-${n}`).certFingerprint,
    lastLanIp: `192.168.1.${100 + n}`,
    // 64 桁 hex（先頭をずらして端末ごとに別のトークンにする）
    authToken: String(n).padStart(2, '0').repeat(32),
    pairedAt: 1000 + n,
    ...overrides
  };
}

const wait = (ms: number) => new Promise<void>((resolve) => setTimeout(resolve, ms));

async function waitFor(pred: () => boolean, timeoutMs = 2000): Promise<void> {
  const start = Date.now();
  while (!pred()) {
    if (Date.now() - start > timeoutMs) throw new Error('waitFor がタイムアウトしました');
    await wait(10);
  }
}

describe('複数端末: SecurityManager（paired.dat v2・旧形式からの移行・5 台上限）', () => {
  const dirs: string[] = [];
  afterEach(() => {
    while (dirs.length > 0) fs.rmSync(dirs.pop()!, { recursive: true, force: true });
  });

  function createManager(dir?: string): { manager: SecurityManager; dir: string } {
    const root = dir ?? createTempDir('linkflow-multi-sec-');
    if (!dir) dirs.push(root);
    return { manager: new SecurityManager({ storageDir: root, safeStorageOverride: null }), dir: root };
  }

  it('端末を追加・上書き・個別に解除でき、再起動後も残る', () => {
    const { manager, dir } = createManager();
    manager.savePairedDevice(makeDevice(1));
    manager.savePairedDevice(makeDevice(2));
    // 同じ deviceId は上書き（台数は増えない）
    manager.savePairedDevice(makeDevice(2, { deviceName: 'Phone 2 (renamed)' }));

    expect(manager.getPairedDevices().map((d) => d.deviceId)).toEqual(['device-1', 'device-2']);
    expect(manager.getPairedDeviceById('device-2')?.deviceName).toBe('Phone 2 (renamed)');
    // 最初にペアリングした端末がアクティブ。後から追加してもアクティブは奪わない
    expect(manager.getActiveDeviceId()).toBe('device-1');
    expect(manager.getPairedDevice()?.deviceId).toBe('device-1');

    expect(manager.setActiveDevice('device-2')).toBe(true);
    expect(manager.setActiveDevice('unknown')).toBe(false);

    const raw = JSON.parse(fs.readFileSync(path.join(dir, 'paired.dat'), 'utf8')) as {
      payload: { version: number; activeDeviceId: string; devices: unknown[] };
    };
    expect(raw.payload.version).toBe(2);
    expect(raw.payload.devices).toHaveLength(2);

    const reloaded = createManager(dir).manager;
    expect(reloaded.getPairedDevices()).toHaveLength(2);
    expect(reloaded.getActiveDeviceId()).toBe('device-2');

    // アクティブ端末を解除すると、残りの先頭がアクティブになる
    expect(reloaded.removePairedDevice('device-2')).toBe(true);
    expect(reloaded.getPairedDevices().map((d) => d.deviceId)).toEqual(['device-1']);
    expect(reloaded.getActiveDeviceId()).toBe('device-1');
    expect(reloaded.removePairedDevice('device-2')).toBe(false);

    // 最後の 1 台を解除するとファイルも消える
    reloaded.removePairedDevice('device-1');
    expect(reloaded.getPairedDevice()).toBeNull();
    expect(fs.existsSync(path.join(dir, 'paired.dat'))).toBe(false);
  });

  it('旧形式（端末 1 台だけの paired.dat）を失わず v2 へ自動移行する', () => {
    const dir = createTempDir('linkflow-multi-legacy-');
    dirs.push(dir);
    const legacy = makeDevice(7);
    fs.writeFileSync(
      path.join(dir, 'paired.dat'),
      JSON.stringify({ encrypted: false, payload: { ...legacy, tailscaleIp: '100.64.0.9' } }),
      'utf8'
    );

    const manager = createManager(dir).manager;
    expect(manager.getPairedDevices()).toHaveLength(1);
    expect(manager.getPairedDevice()).toMatchObject({
      deviceId: 'device-7',
      authToken: legacy.authToken,
      lastLanIp: legacy.lastLanIp
    });
    expect(manager.getActiveDeviceId()).toBe('device-7');

    // ファイルも v2 に書き換わっている
    const raw = JSON.parse(fs.readFileSync(path.join(dir, 'paired.dat'), 'utf8')) as {
      payload: { version: number; devices: Array<{ deviceId: string }> };
    };
    expect(raw.payload.version).toBe(2);
    expect(raw.payload.devices.map((d) => d.deviceId)).toEqual(['device-7']);

    // 移行後に端末を足しても既存のペアリングは残る
    manager.savePairedDevice(makeDevice(8));
    expect(createManager(dir).manager.getPairedDevices().map((d) => d.deviceId)).toEqual([
      'device-7',
      'device-8'
    ]);
  });

  it('最大 5 台まで。6 台目は分かりやすいエラーで断り、既存端末の再ペアリングは通す', () => {
    const { manager } = createManager();
    for (let n = 1; n <= MAX_PAIRED_DEVICES; n += 1) {
      expect(manager.canPairDevice(`device-${n}`)).toBe(true);
      manager.savePairedDevice(makeDevice(n));
    }
    expect(MAX_PAIRED_DEVICES).toBe(5);
    expect(manager.canPairDevice('device-6')).toBe(false);
    // 既に登録済みの端末は、満杯でも再ペアリング（上書き）できる
    expect(manager.canPairDevice('device-3')).toBe(true);
    manager.savePairedDevice(makeDevice(3, { deviceName: 'Phone 3 again' }));

    expect(() => manager.savePairedDevice(makeDevice(6))).toThrow(PairedDeviceLimitError);
    try {
      manager.savePairedDevice(makeDevice(6));
    } catch (err) {
      expect((err as Error).message).toContain('最大 5 台');
    }
    expect(manager.getPairedDevices()).toHaveLength(5);
  });

  it('authToken から端末を特定し、別端末のトークンや不正なトークンは通さない', () => {
    const { manager } = createManager();
    manager.savePairedDevice(makeDevice(1));
    manager.savePairedDevice(makeDevice(2));
    expect(manager.findPairedDeviceByToken(makeDevice(2).authToken)?.deviceId).toBe('device-2');
    expect(manager.findPairedDeviceByToken(makeDevice(1).authToken.toUpperCase())?.deviceId).toBe(
      'device-1'
    );
    expect(manager.findPairedDeviceByToken('f'.repeat(64))).toBeNull();
    expect(manager.findPairedDeviceByToken('')).toBeNull();
    expect(manager.findPairedDeviceByToken(null)).toBeNull();
  });

  it('ネットワーク情報の更新は端末ごとに行う（deviceId 省略時はアクティブ端末）', () => {
    const { manager } = createManager();
    manager.savePairedDevice(makeDevice(1));
    manager.savePairedDevice(makeDevice(2));
    manager.updatePairedDeviceNetwork({ lastLanIp: '10.0.0.2' }, 'device-2');
    manager.updatePairedDeviceNetwork({ androidPort: 51999 });
    expect(manager.getPairedDeviceById('device-2')?.lastLanIp).toBe('10.0.0.2');
    expect(manager.getPairedDeviceById('device-1')?.androidPort).toBe(51999);
    expect(manager.getPairedDeviceById('device-1')?.lastLanIp).toBe(makeDevice(1).lastLanIp);
  });
});

describe('複数端末: LinkFlowServer（端末ごとの接続・クリップボード全端末送信・上限）', () => {
  const cleanups: Array<() => Promise<void> | void> = [];
  afterEach(async () => {
    while (cleanups.length > 0) await cleanups.pop()!();
  });

  function setup(callbacks: LinkFlowServerCallbacks = {}, deviceCount = 2) {
    const tempRoot = createTempDir('linkflow-multi-srv-');
    const security = new SecurityManager({
      storageDir: path.join(tempRoot, 'store'),
      pcName: 'TEST-PC',
      safeStorageOverride: null,
      defaultSettings: {
        photosDir: path.join(tempRoot, 'photos'),
        downloadsDir: path.join(tempRoot, 'downloads')
      }
    });
    const devices: PairedDeviceInfo[] = [];
    for (let n = 1; n <= deviceCount; n += 1) {
      const d = makeDevice(n);
      security.savePairedDevice(d);
      devices.push(d);
    }
    const transfer = new TransferManager(() => security.getSettings(), {
      copyImageToClipboard: () => false,
      showNotification: () => {}
    });
    const server = new LinkFlowServer({
      port: 0,
      host: '127.0.0.1',
      security,
      transfer,
      keepaliveIntervalMs: 60_000,
      callbacks
    });
    cleanups.push(async () => {
      await server.stop();
      fs.rmSync(tempRoot, { recursive: true, force: true });
    });
    return { security, server, devices };
  }

  async function connect(port: number, device: PairedDeviceInfo) {
    const messages: Array<Record<string, unknown>> = [];
    const ws = new WebSocket(`wss://127.0.0.1:${port}/ws`, {
      rejectUnauthorized: false,
      headers: { Authorization: `Bearer ${device.authToken}` }
    });
    ws.on('message', (data) => {
      messages.push(JSON.parse(data.toString('utf8')) as Record<string, unknown>);
    });
    await new Promise<void>((resolve, reject) => {
      ws.once('open', () => resolve());
      ws.once('error', reject);
    });
    cleanups.push(() => {
      ws.terminate();
    });
    return { ws, messages };
  }

  function postJson(
    port: number,
    token: string | null,
    reqPath: string,
    body: unknown
  ): Promise<{ statusCode: number; body: string }> {
    const payload = Buffer.from(JSON.stringify(body));
    return new Promise((resolve, reject) => {
      const req = https.request(
        {
          host: '127.0.0.1',
          port,
          method: 'POST',
          path: reqPath,
          rejectUnauthorized: false,
          headers: {
            'Content-Type': 'application/json',
            'Content-Length': payload.length,
            ...(token ? { Authorization: `Bearer ${token}` } : {})
          }
        },
        (res) => {
          const chunks: Buffer[] = [];
          res.on('data', (c: Buffer) => chunks.push(c));
          res.on('end', () =>
            resolve({ statusCode: res.statusCode ?? 0, body: Buffer.concat(chunks).toString('utf8') })
          );
        }
      );
      req.on('error', reject);
      req.end(payload);
    });
  }

  it('2 台が同時に WebSocket でつながり、受信は端末ごとに区別される', async () => {
    const connected: Array<string | undefined> = [];
    const disconnected: Array<string | undefined> = [];
    const notifications: Array<{ key: string; deviceId?: string }> = [];
    const batteries: Array<{ level: number; deviceId?: string }> = [];
    const { server, devices } = setup({
      onWsConnected: (_ip, deviceId) => connected.push(deviceId),
      onWsDisconnected: (deviceId) => disconnected.push(deviceId),
      onNotificationPosted: (msg, deviceId) => notifications.push({ key: msg.key, deviceId }),
      onDeviceStatus: (msg, deviceId) => batteries.push({ level: msg.batteryLevel, deviceId })
    });
    const port = await server.start();
    const a = await connect(port, devices[0]);
    const b = await connect(port, devices[1]);
    await waitFor(() => connected.length === 2);

    expect(connected.sort()).toEqual(['device-1', 'device-2']);
    expect(server.hasActiveWsClientFor('device-1')).toBe(true);
    expect(server.hasActiveWsClientFor('device-2')).toBe(true);
    expect(server.getConnectedDeviceIds().sort()).toEqual(['device-1', 'device-2']);

    // 同じ通知キー "k" を別々の端末が送っても、(deviceId, key) で区別できる
    const posted = (key: string) =>
      JSON.stringify({
        type: 'notification_posted',
        key,
        packageName: 'pkg',
        appName: 'App',
        title: 't',
        text: 'x',
        otpCode: null,
        canReply: false,
        postedAt: 1
      });
    a.ws.send(posted('k'));
    b.ws.send(posted('k'));
    a.ws.send(JSON.stringify({ type: 'device_status', batteryLevel: 80, isCharging: false, ts: 1 }));
    b.ws.send(JSON.stringify({ type: 'device_status', batteryLevel: 15, isCharging: true, ts: 1 }));
    await waitFor(() => notifications.length === 2 && batteries.length === 2);
    expect(notifications).toEqual(
      expect.arrayContaining([
        { key: 'k', deviceId: 'device-1' },
        { key: 'k', deviceId: 'device-2' }
      ])
    );
    expect(batteries).toEqual(
      expect.arrayContaining([
        { level: 80, deviceId: 'device-1' },
        { level: 15, deviceId: 'device-2' }
      ])
    );

    // 片方だけ切れても、もう片方は切れない
    a.ws.close();
    await waitFor(() => disconnected.length === 1);
    expect(disconnected).toEqual(['device-1']);
    expect(server.hasActiveWsClientFor('device-1')).toBe(false);
    expect(server.hasActiveWsClientFor('device-2')).toBe(true);
    expect(server.hasActiveWsClient).toBe(true);
  });

  it('発表モードの開始・終了を端末ごとに受け取り、形の違うものは無視する', async () => {
    const states: Array<{ active: boolean; deviceId: string }> = [];
    const { server, devices } = setup({
      onPresentationState: (active, deviceId) => states.push({ active, deviceId })
    });
    const port = await server.start();
    const a = await connect(port, devices[0]);
    a.ws.send(JSON.stringify({ type: 'presentation_state', active: 'yes' }));
    a.ws.send(JSON.stringify({ type: 'presentation_state', active: true }));
    a.ws.send(JSON.stringify({ type: 'presentation_state', active: false }));
    await waitFor(() => states.length === 2);
    expect(states).toEqual([
      { active: true, deviceId: 'device-1' },
      { active: false, deviceId: 'device-1' }
    ]);
  });

  it('PC のクリップボードは接続中の全端末へ送り、端末から来た内容を他の端末へ転送しない', async () => {
    const received: Array<{ text: string; deviceId?: string; origin: string }> = [];
    const { server, devices } = setup({
      onClipboardText: ({ text, deviceId, origin }) => {
        received.push({ text, deviceId, origin });
      }
    });
    const port = await server.start();
    const a = await connect(port, devices[0]);
    const b = await connect(port, devices[1]);

    // PC → 全端末
    expect(server.sendWsClipboardText('from-pc')).toBe(true);
    await waitFor(() => a.messages.length === 1 && b.messages.length === 1);
    for (const m of [a.messages[0], b.messages[0]]) {
      expect(m).toMatchObject({
        type: 'clipboard_sync',
        kind: 'text',
        text: 'from-pc',
        origin: 'pc',
        hash: hashClipboardText('from-pc')
      });
    }

    // 端末を指定すると、その端末だけに送る
    expect(server.sendWsClipboardText('only-b', undefined, 'device-2')).toBe(true);
    await waitFor(() => b.messages.length === 2);
    await wait(80);
    expect(a.messages).toHaveLength(1);
    expect(b.messages[1]).toMatchObject({ text: 'only-b' });

    // 端末 A から来たクリップボードは PC に届くだけで、端末 B へは転送されない
    a.ws.send(
      JSON.stringify({
        type: 'clipboard_sync',
        kind: 'text',
        text: 'from-a',
        hash: hashClipboardText('from-a'),
        origin: 'android',
        ts: 1
      })
    );
    await waitFor(() => received.length === 1);
    await wait(120);
    expect(received[0]).toMatchObject({ text: 'from-a', deviceId: 'device-1', origin: 'android' });
    expect(b.messages).toHaveLength(2);
    expect(a.messages).toHaveLength(1);
  });

  it('直結 WebSocket が無い端末は、その端末の中継経路で送る（端末ごとに切り替わる）', async () => {
    const { server, devices } = setup();
    const port = await server.start();
    const a = await connect(port, devices[0]);
    const relayed: Array<{ deviceId: string; text: string }> = [];
    server.setRelaySender('device-1', (text) => {
      relayed.push({ deviceId: 'device-1', text });
      return true;
    });
    server.setRelaySender('device-2', (text) => {
      relayed.push({ deviceId: 'device-2', text });
      return true;
    });

    // device-1 は直結があるので中継を使わず、device-2 だけ中継で届く
    expect(server.sendWsClipboardText('hello')).toBe(true);
    await waitFor(() => a.messages.length === 1);
    expect(relayed.map((r) => r.deviceId)).toEqual(['device-2']);
    expect(JSON.parse(relayed[0].text)).toMatchObject({ type: 'clipboard_sync', text: 'hello' });

    // 指定した端末の中継だけに送れる
    expect(server.sendWsToDevice('device-2', { type: 'find_phone', action: 'start' })).toBe(true);
    expect(relayed.map((r) => r.deviceId)).toEqual(['device-2', 'device-2']);
    expect(server.sendWsToDevice('unknown-device', { type: 'find_phone', action: 'start' })).toBe(false);
  });

  it('中継から届いたメッセージも端末ごとに処理される', async () => {
    const seen: Array<{ deviceId?: string; key: string }> = [];
    const { server } = setup({
      onNotificationRemoved: (msg, deviceId) => seen.push({ deviceId, key: msg.key })
    });
    await server.start();
    server.dispatchExternalWsMessage(
      JSON.stringify({ type: 'notification_removed', key: 'k1' }),
      'device-2'
    );
    // 端末を省略した従来の呼び方は、アクティブ端末（最初の端末）の分として扱う
    server.dispatchExternalWsMessage(JSON.stringify({ type: 'notification_removed', key: 'k2' }));
    expect(seen).toEqual([
      { deviceId: 'device-2', key: 'k1' },
      { deviceId: 'device-1', key: 'k2' }
    ]);
  });

  it('どの端末のトークンでも HTTP が通り、送信元の端末が分かる。未登録のトークンは 401', async () => {
    const urls: Array<{ url: string; deviceId?: string }> = [];
    const { server, devices } = setup({
      onOpenUrl: (url, deviceId) => {
        urls.push({ url, deviceId });
      }
    });
    const port = await server.start();
    const res2 = await postJson(port, devices[1].authToken, '/api/open-url', {
      url: 'https://example.com/b'
    });
    expect(res2.statusCode).toBe(200);
    const res1 = await postJson(port, devices[0].authToken, '/api/open-url', {
      url: 'https://example.com/a'
    });
    expect(res1.statusCode).toBe(200);
    expect(urls).toEqual([
      { url: 'https://example.com/b', deviceId: 'device-2' },
      { url: 'https://example.com/a', deviceId: 'device-1' }
    ]);

    const bad = await postJson(port, 'f'.repeat(64), '/api/open-url', { url: 'https://example.com/x' });
    expect(bad.statusCode).toBe(401);
  });

  it('6 台目のペアリング要求は 409 と分かりやすいメッセージで断る', async () => {
    const { server, security } = setup({}, MAX_PAIRED_DEVICES);
    const port = await server.start();
    const issued = security.issuePairToken();
    const res = await postJson(port, null, '/api/pair', {
      pairToken: issued.token,
      deviceId: 'device-6',
      deviceName: 'Sixth',
      androidPort: 51821,
      androidCertFingerprint: generateSelfSignedCert('android-6').certFingerprint
    });
    expect(res.statusCode).toBe(409);
    const body = JSON.parse(res.body) as { error: string; message: string };
    expect(body.error).toBe('device_limit_reached');
    expect(body.message).toContain('最大 5 台');
    expect(security.getPairedDevices()).toHaveLength(5);

    // 既に登録済みの端末は、満杯でも再ペアリングできる
    const again = security.issuePairToken();
    const ok = await postJson(port, null, '/api/pair', {
      pairToken: again.token,
      deviceId: 'device-3',
      deviceName: 'Phone 3 (re-pair)',
      androidPort: 51821,
      androidCertFingerprint: generateSelfSignedCert('android-3').certFingerprint
    });
    expect(ok.statusCode).toBe(200);
    expect(security.getPairedDeviceById('device-3')?.deviceName).toBe('Phone 3 (re-pair)');
    expect(security.getPairedDevices()).toHaveLength(5);
  });
});

describe('複数端末: 通知を (deviceId, key) で区別する', () => {
  it('別の端末が同じキーの通知を出しても上書きし合わず、個別に消せる', () => {
    const mirror = new NotificationMirrorManager({
      getSettings: () => ({ notificationMirrorEnabled: true, privacyMode: false, autoCopyOtp: false }) as never,
      copyOtp: () => {},
      notify: () => {}
    });
    const msg = (key: string, title: string) => ({
      type: 'notification_posted' as const,
      key,
      packageName: 'pkg',
      appName: 'App',
      title,
      text: '本文',
      otpCode: null,
      canReply: true,
      postedAt: 1
    });
    mirror.handlePosted(msg('same-key', 'from phone'), 'device-1', 'Phone 1');
    mirror.handlePosted(msg('same-key', 'from tablet'), 'device-2', 'Tablet 2');
    expect(mirror.getNotifications().map((n) => [n.deviceId, n.title])).toEqual([
      ['device-2', 'from tablet'],
      ['device-1', 'from phone']
    ]);
    expect(mirror.getNotifications()[0].deviceName).toBe('Tablet 2');

    // 同じ (deviceId, key) は更新（重複しない）
    mirror.handlePosted(msg('same-key', 'phone updated'), 'device-1', 'Phone 1');
    expect(mirror.getNotifications()).toHaveLength(2);

    // 端末を指定して消すと、その端末の通知だけ消える
    expect(mirror.handleRemoved({ type: 'notification_removed', key: 'same-key' }, 'device-1')).toBe(true);
    expect(mirror.getNotifications().map((n) => n.deviceId)).toEqual(['device-2']);
    expect(mirror.dismiss('same-key', 'device-1')).toBe(false);

    // ペアリング解除した端末の通知をまとめて消す
    mirror.handlePosted(msg('x', 'x'), 'device-1', 'Phone 1');
    mirror.clearDevice('device-2');
    expect(mirror.getNotifications().map((n) => n.deviceId)).toEqual(['device-1']);
  });
});

describe('複数端末: DiscoveryManager（端末ごとの到達性と独立したバックオフ）', () => {
  it('端末ごとに探索し、1 台が失敗しても他の端末の状態に影響しない', async () => {
    const devices = [makeDevice(1), makeDevice(2)];
    const security = {
      getPairedDevice: () => devices[0],
      getPairedDevices: () => devices
    };
    const knocked: string[] = [];
    const reachable = new Set(['192.168.1.101']);
    const clients = new Map(
      devices.map((d) => [
        d.deviceId,
        {
          knock: async (host: string) => {
            knocked.push(`${d.deviceId}@${host}`);
            return { ok: reachable.has(host) };
          }
        }
      ])
    );
    const dm = new DiscoveryManager(
      security as never,
      (deviceId) => (clients.get(deviceId ?? 'device-1') ?? null) as never,
      {},
      { gatewayDetector: async () => null, isWsConnected: (id) => id === 'device-1' }
    );

    expect(await dm.knockOnce()).toBe(true);
    expect(knocked.sort()).toEqual(['device-1@192.168.1.101', 'device-2@192.168.1.102']);
    expect(dm.getNetworkSnapshot('device-1').androidReachable).toBe(true);
    expect(dm.getNetworkSnapshot('device-1').activeHost).toBe('192.168.1.101');
    expect(dm.getNetworkSnapshot('device-2').androidReachable).toBe(false);
    expect(dm.getNetworkSnapshot('device-2').activeHost).toBeNull();
    // 引数なしはアクティブ端末（先頭）の値
    expect(dm.getNetworkSnapshot().activeHost).toBe('192.168.1.101');

    // バックオフは端末ごと: device-2 の失敗はアクティブの device-1 の間隔に影響しない
    await dm.knockOnce();
    await dm.knockOnce();
    expect(dm.getCurrentKnockIntervalMs()).toBe(60_000); // device-1 は WS 接続中

    // 到達できていない端末へは、中継があるかどうかに関係なく直結の候補だけを返す
    expect(dm.resolveBestTargetHost('device-2')).toBe('192.168.1.102');
    expect(dm.resolveBestTargetHost('device-1')).toBe('192.168.1.101');

    // 解除した端末の状態は捨てる
    dm.forgetDevice('device-2');
    expect(dm.getNetworkSnapshot('device-2').activeHost).toBeNull();
  });
});

describe('複数端末: ADB の端末選びから emulator-* を除外する', () => {
  it('エミュレーターを除き、adbSerial → lastLanIp:* → 先頭の実機の順に選ぶ', () => {
    const serials = ['emulator-5554', 'R58M12345AB', '192.168.1.50:5555', 'emulator-5556'];
    expect(filterPhysicalAdbDevices(serials)).toEqual(['R58M12345AB', '192.168.1.50:5555']);
    expect(pickPreferredAdbSerial(serials)).toBe('R58M12345AB');
    expect(pickPreferredAdbSerial(serials, { lastLanIp: '192.168.1.50' })).toBe('192.168.1.50:5555');
    expect(pickPreferredAdbSerial(serials, { adbSerial: 'R58M12345AB', lastLanIp: '192.168.1.50' })).toBe(
      'R58M12345AB'
    );
    // adbSerial が一覧に無ければ lastLanIp、それも無ければ先頭の実機
    expect(pickPreferredAdbSerial(serials, { adbSerial: 'gone', lastLanIp: '10.9.9.9' })).toBe('R58M12345AB');
    // エミュレーターしか無いときは「実機なし」
    expect(pickPreferredAdbSerial(['emulator-5554'])).toBeNull();
    // エミュレーターを adbSerial で指定しても選ばない
    expect(pickPreferredAdbSerial(['emulator-5554', 'R58M12345AB'], { adbSerial: 'emulator-5554' })).toBe(
      'R58M12345AB'
    );
  });
});

describe('複数端末: DeviceSession（端末ごとの接続状態・直結/中継の切り替え）', () => {
  function createSession(device: PairedDeviceInfo, directWs: Set<string>) {
    const hooks: DeviceSessionHooks = {
      getSettings: () => ({ relayEnabled: false, relayUrl: '' }) as never,
      getLocalPcPort: () => 51820,
      getPcCertFingerprint: () => 'a'.repeat(64),
      isSystemSuspended: () => false,
      hasDirectWs: (id) => directWs.has(id),
      dispatchWs: () => {},
      onChanged: () => {},
      onScreenSubscriptionChanged: () => {},
      forceLowQuality: () => {}
    };
    return new DeviceSession(device, hooks, { getSettings: () => ({}) as never, notify: () => {} });
  }

  it('状態は端末ごとに独立し、接続先は 直結 > 中継 の順に 1 か所で決まる', () => {
    const directWs = new Set<string>();
    const s1 = createSession(makeDevice(1), directWs);
    const s2 = createSession(makeDevice(2), directWs);

    s1.markWsConnected();
    directWs.add('device-1');
    expect(s1.isConnected()).toBe(true);
    expect(s2.isConnected()).toBe(false);

    // 端末ごとの電池・名前
    s1.applyDeviceStatus({ type: 'device_status', batteryLevel: 90, isCharging: false, ts: 1 });
    s2.applyDeviceStatus({ type: 'device_status', batteryLevel: 10, isCharging: false, ts: 1 });
    expect(s1.lowBattery.getStatus()?.batteryLevel).toBe(90);
    expect(s2.lowBattery.getStatus()?.batteryLevel).toBe(10);

    const discovery = {
      getNetworkSnapshot: (id?: string) =>
        ({ activeHost: id === 'device-1' ? '192.168.1.101' : null }) as never,
      resolveBestTargetHost: (id?: string) => (id === 'device-2' ? '192.168.1.102' : null)
    };
    // 直結で到達できる端末はそのホスト
    expect(s1.resolveTargetHost(discovery)).toBe('192.168.1.101');
    // 直結が無く中継もつながっていなければ、直結の候補
    expect(s2.resolveTargetHost(discovery)).toBe('192.168.1.102');
    // 中継がつながると、直結が見つからない端末は中継の仮想ホストへ
    (s2 as unknown as { relayTunnel: { isConnected: () => boolean; stop: () => void } }).relayTunnel = {
      isConnected: () => true,
      stop: () => {}
    };
    expect(s2.isViaRelay()).toBe(true);
    expect(s2.resolveTargetHost(discovery)).toBe(RELAY_VIRTUAL_HOST);
    // 直結 WS が張られている端末は、中継がつながっていても「中継経由」とはみなさない
    (s1 as unknown as { relayTunnel: { isConnected: () => boolean; stop: () => void } }).relayTunnel = {
      isConnected: () => true,
      stop: () => {}
    };
    expect(s1.isViaRelay()).toBe(false);

    const summary = s2.toSummary(makeDevice(2), false, {
      pcHosts: [],
      tetheringGatewayIp: null,
      activeHost: null,
      androidReachable: false,
      lastKnockAt: null,
      resolvedTransport: null
    });
    expect(summary).toMatchObject({
      deviceId: 'device-2',
      isActive: false,
      wsConnected: true, // 中継経由で接続中
      transport: 'relay' // 直結 WS が無く中継がつながっているので経路は中継
    });
    expect(JSON.stringify(summary)).not.toContain(makeDevice(2).authToken);

    s1.destroy();
    s2.destroy();
  });
});
