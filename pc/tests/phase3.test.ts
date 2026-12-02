import fs from 'node:fs';
import https from 'node:https';
import os from 'node:os';
import path from 'node:path';
import { afterEach, describe, expect, it } from 'vitest';
import { WebSocket } from 'ws';
import {
  PcScreenStreamer,
  SCREEN_QUALITY_PRESETS,
  type ScreenCaptureOptions
} from '../electron/pcScreenStreamer';
import {
  isValidPhoneControl,
  isValidRemoteInput,
  packScreenFrame,
  unpackScreenFrame,
  type PhoneControlWsMessage,
  type PhoneScreenControlMessage,
  type ScreenQuality
} from '../electron/protocol';
import { ScrcpyManager, type ScrcpyChildProcessLike } from '../electron/scrcpyManager';
import { SecurityManager } from '../electron/security';
import { LinkFlowServer } from '../electron/server';
import { TransferManager } from '../electron/transfer';
import type { AppSettings } from '../electron/types';

function createTempDir(prefix: string): string {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

function pinnedHttpsGet(
  port: number,
  reqPath: string,
  headers: Record<string, string>
): Promise<{ statusCode: number; headers: Record<string, string | string[] | undefined>; body: Buffer }> {
  return new Promise((resolve, reject) => {
    const req = https.request(
      {
        host: '127.0.0.1',
        port,
        method: 'GET',
        path: reqPath,
        headers,
        rejectUnauthorized: false
      },
      (res) => {
        const chunks: Buffer[] = [];
        res.on('data', (c: Buffer) => chunks.push(c));
        res.on('end', () => {
          resolve({
            statusCode: res.statusCode ?? 0,
            headers: res.headers,
            body: Buffer.concat(chunks)
          });
        });
      }
    );
    req.on('error', reject);
    req.end();
  });
}

function connectWs(url: string, headers: Record<string, string>): Promise<WebSocket> {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(url, {
      headers,
      rejectUnauthorized: false
    });
    ws.once('open', () => resolve(ws));
    ws.once('error', reject);
  });
}

function expectWsRejected401(url: string): Promise<void> {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(url, { rejectUnauthorized: false });
    ws.once('unexpected-response', (_req, res) => {
      try {
        expect(res.statusCode).toBe(401);
        ws.close();
        resolve();
      } catch (err) {
        reject(err);
      }
    });
    ws.once('open', () => {
      ws.close();
      reject(new Error('Expected 401 rejection, but WebSocket opened'));
    });
    ws.once('error', () => {
      // unexpected-response 後の close error は無視
    });
  });
}

function waitForCondition(predicate: () => boolean, timeoutMs = 2000): Promise<void> {
  const startedAt = Date.now();
  return new Promise((resolve, reject) => {
    const timer = setInterval(() => {
      if (predicate()) {
        clearInterval(timer);
        resolve();
        return;
      }
      if (Date.now() - startedAt > timeoutMs) {
        clearInterval(timer);
        reject(new Error('Timed out waiting for condition'));
      }
    }, 15);
  });
}

describe('Phase 3: 画面バイナリフレーム・PCストリーミング・scrcpy・統合テスト', () => {
  const cleanups: Array<() => Promise<void> | void> = [];

  afterEach(async () => {
    while (cleanups.length > 0) {
      const fn = cleanups.pop()!;
      await fn();
    }
  });

  it('packScreenFrame / unpackScreenFrame の往復変換と不正データ拒否', () => {
    const sampleJpeg = Buffer.from([0xff, 0xd8, 0xff, 0xe0, 0x00, 0x10, 0x4a, 0x46, 0xff, 0xd9]);
    const packed = packScreenFrame(1280, 720, sampleJpeg);
    expect(packed.length).toBe(8 + sampleJpeg.length);
    expect(packed.readUInt32BE(0)).toBe(1280);
    expect(packed.readUInt32BE(4)).toBe(720);

    const unpacked = unpackScreenFrame(packed);
    expect(unpacked).not.toBeNull();
    expect(unpacked!.width).toBe(1280);
    expect(unpacked!.height).toBe(720);
    expect(Buffer.compare(unpacked!.jpegBuffer, sampleJpeg)).toBe(0);

    // 不正フレーム: 短すぎる・ヘッダのみで JPEG 空・幅0・高さ0
    expect(unpackScreenFrame(Buffer.alloc(4))).toBeNull();
    expect(unpackScreenFrame(Buffer.alloc(8))).toBeNull();
    const zeroWidth = Buffer.alloc(12);
    zeroWidth.writeUInt32BE(0, 0);
    zeroWidth.writeUInt32BE(100, 4);
    expect(unpackScreenFrame(zeroWidth)).toBeNull();

    const zeroHeight = Buffer.alloc(12);
    zeroHeight.writeUInt32BE(100, 0);
    zeroHeight.writeUInt32BE(0, 4);
    expect(unpackScreenFrame(zeroHeight)).toBeNull();
  });

  it('isValidPhoneControl と isValidRemoteInput (Phase 3 絶対座標) の検証', () => {
    expect(isValidPhoneControl({ action: 'tap', xRatio: 0.5, yRatio: 0.25 })).toBe(true);
    expect(
      isValidPhoneControl({
        action: 'swipe',
        startXRatio: 0.1,
        startYRatio: 0.8,
        endXRatio: 0.9,
        endYRatio: 0.2,
        durationMs: 300
      })
    ).toBe(true);
    expect(isValidPhoneControl({ action: 'long_press', xRatio: 0.5, yRatio: 0.5, durationMs: 600 })).toBe(true);
    expect(isValidPhoneControl({ action: 'global_action', command: 'back' })).toBe(true);
    expect(isValidPhoneControl({ action: 'global_action', command: 'home' })).toBe(true);
    expect(isValidPhoneControl({ action: 'global_action', command: 'recents' })).toBe(true);
    expect(isValidPhoneControl({ action: 'text_input', text: 'こんにちは' })).toBe(true);

    // 不正値
    expect(isValidPhoneControl(null)).toBe(false);
    expect(isValidPhoneControl({ action: 'tap', xRatio: 1.2, yRatio: 0.5 })).toBe(false);
    expect(isValidPhoneControl({ action: 'tap', xRatio: -0.01, yRatio: 0.5 })).toBe(false);
    expect(isValidPhoneControl({ action: 'global_action', command: 'invalid' })).toBe(false);
    expect(isValidPhoneControl({ action: 'text_input', text: 123 })).toBe(false);
    expect(isValidPhoneControl({ action: 'text_input', text: 'a'.repeat(16385) })).toBe(false);
    expect(isValidPhoneControl({ action: 'unknown' })).toBe(false);

    // Phase 3 remote_input 拡張
    expect(isValidRemoteInput({ action: 'mouse_abs_move', xRatio: 0.5, yRatio: 0.5 })).toBe(true);
    expect(
      isValidRemoteInput({
        action: 'mouse_abs_click',
        xRatio: 0.25,
        yRatio: 0.75,
        button: 'right',
        doubleClick: true
      })
    ).toBe(true);
    expect(
      isValidRemoteInput({
        action: 'mouse_drag',
        startXRatio: 0.1,
        startYRatio: 0.2,
        endXRatio: 0.6,
        endYRatio: 0.8
      })
    ).toBe(true);
    expect(isValidRemoteInput({ action: 'mouse_abs_move', xRatio: 1.5, yRatio: 0.5 })).toBe(false);
    expect(isValidRemoteInput({ action: 'mouse_abs_click', xRatio: 0.5, yRatio: -0.1 })).toBe(false);
    expect(
      isValidRemoteInput({
        action: 'mouse_drag',
        startXRatio: 0.1,
        startYRatio: 0.2,
        endXRatio: 0.6,
        endYRatio: 1.01
      })
    ).toBe(false);
  });

  it('PcScreenStreamer は購読者数に応じて開始・停止し、画質切り替えを反映する', async () => {
    const captureCalls: Array<{ quality: ScreenQuality; options: ScreenCaptureOptions }> = [];
    const emittedFrames: Buffer[] = [];

    const streamer = new PcScreenStreamer({
      initialQuality: 'normal',
      captureProvider: async (options) => {
        const quality: ScreenQuality = options.maxWidth <= 960 ? 'low' : 'normal';
        captureCalls.push({ quality, options });
        return {
          width: options.maxWidth,
          height: 720,
          jpegBuffer: Buffer.from([0xff, 0xd8, quality === 'low' ? 0x01 : 0x02, 0xff, 0xd9])
        };
      },
      onFrame: (packed) => {
        emittedFrames.push(packed);
      }
    });
    cleanups.push(() => streamer.stop());

    expect(streamer.isRunning()).toBe(false);
    streamer.setSubscriberCount(1);
    expect(streamer.isRunning()).toBe(true);

    await waitForCondition(() => emittedFrames.length >= 1);
    expect(captureCalls[0].quality).toBe('normal');

    const unpackedFirst = unpackScreenFrame(emittedFrames[0]);
    expect(unpackedFirst?.width).toBe(SCREEN_QUALITY_PRESETS.normal.maxWidth);

    streamer.setQuality('low');
    const singleLow = await streamer.captureSingleFrame('low');
    expect(singleLow?.width).toBe(SCREEN_QUALITY_PRESETS.low.maxWidth);

    streamer.setSubscriberCount(0);
    expect(streamer.isRunning()).toBe(false);
  });

  it('ScrcpyManager は設定パス解決・未導入判定・起動停止状態を管理する', async () => {
    const tempRoot = createTempDir('linkflow-scrcpy-');
    cleanups.push(() => fs.rmSync(tempRoot, { recursive: true, force: true }));

    const security = new SecurityManager({
      storageDir: path.join(tempRoot, 'store'),
      pcName: 'TEST-PC',
      safeStorageOverride: null
    });

    const existingFiles = new Set<string>();
    const fakeExecutable = path.join(tempRoot, 'scrcpy.exe');
    let adbDevicesStdout = 'List of devices attached\n';
    let killCalled = false;
    let exitListeners: Array<(code: number | null, signal: NodeJS.Signals | null) => void> = [];

    const manager = new ScrcpyManager({
      getSettings: (): AppSettings => security.getSettings(),
      projectRootDir: tempRoot,
      fileExists: (p) => existingFiles.has(p),
      execRunner: async (command) => {
        if (command.toLowerCase().includes('adb')) {
          return { stdout: adbDevicesStdout, stderr: '' };
        }
        throw new Error('not found');
      },
      spawnRunner: () => {
        exitListeners = [];
        const proc: ScrcpyChildProcessLike = {
          killed: false,
          on(event, listener) {
            if (event === 'exit') {
              exitListeners.push(listener as (code: number | null, signal: NodeJS.Signals | null) => void);
            }
            return proc;
          },
          kill() {
            killCalled = true;
            proc.killed = true;
            for (const fn of exitListeners) fn(0, null);
            return true;
          }
        };
        return proc;
      },
      platform: 'win32'
    });

    // 未導入状態
    const unavailable = await manager.getStatus();
    expect(unavailable.installed).toBe(false);
    expect(unavailable.running).toBe(false);
    await expect(manager.launch()).rejects.toThrow();

    // 設定パスに存在・ADB 端末あり
    security.updateSettings({ scrcpyPath: fakeExecutable });
    existingFiles.add(fakeExecutable);
    adbDevicesStdout = 'List of devices attached\nemulator-5554\tdevice\n';

    const available = await manager.getStatus();
    expect(available.installed).toBe(true);
    expect(available.executablePath).toBe(fakeExecutable);
    expect(available.adbDevices).toEqual(['emulator-5554']);

    const launched = await manager.launch();
    expect(launched.running).toBe(true);

    manager.stop();
    expect(killCalled).toBe(true);
    expect((await manager.getStatus()).running).toBe(false);
  });

  it('ScrcpyManager はワイヤレス ADB 操作と UHID シームレスカーソルを正しく管理する', async () => {
    const tempRoot = createTempDir('linkflow-scrcpy-uhid-');
    cleanups.push(() => fs.rmSync(tempRoot, { recursive: true, force: true }));

    const fakeExecutable = path.join(tempRoot, 'scrcpy.exe');
    const existingFiles = new Set<string>([fakeExecutable]);
    const security = new SecurityManager({
      storageDir: path.join(tempRoot, 'store'),
      pcName: 'TEST-PC',
      safeStorageOverride: null,
      defaultSettings: { scrcpyPath: fakeExecutable }
    });

    const execCalls: Array<{ cmd: string; args: string[] }> = [];
    const spawnCalls: Array<{ cmd: string; args: string[] }> = [];
    let adbDevicesOut = 'List of devices attached\n';

    const manager = new ScrcpyManager({
      getSettings: () => security.getSettings(),
      projectRootDir: tempRoot,
      fileExists: (p) => existingFiles.has(p),
      execRunner: async (cmd, args) => {
        execCalls.push({ cmd, args });
        if (args[0] === 'devices') return { stdout: adbDevicesOut, stderr: '' };
        if (args[0] === 'pair') return { stdout: `Successfully paired to ${args[1]}`, stderr: '' };
        if (args[0] === 'connect') {
          adbDevicesOut = `List of devices attached\n${args[1]}\tdevice\n`;
          return { stdout: `connected to ${args[1]}`, stderr: '' };
        }
        if (args[0] === 'disconnect') {
          adbDevicesOut = 'List of devices attached\n';
          return { stdout: 'disconnected everything', stderr: '' };
        }
        if (args.includes('tcpip')) return { stdout: 'restarting in TCP mode port: 5555', stderr: '' };
        throw new Error('unexpected exec');
      },
      spawnRunner: (cmd, args) => {
        spawnCalls.push({ cmd, args });
        const listeners: Array<(code: number | null, signal: NodeJS.Signals | null) => void> = [];
        const proc: ScrcpyChildProcessLike = {
          killed: false,
          on(event, listener) {
            if (event === 'exit') {
              listeners.push(listener as (code: number | null, signal: NodeJS.Signals | null) => void);
            }
            return proc;
          },
          kill() {
            proc.killed = true;
            for (const fn of listeners) fn(0, null);
            return true;
          }
        };
        return proc;
      },
      platform: 'win32'
    });

    const pairRes = await manager.adbPair('192.168.11.20:41234', '123456');
    expect(pairRes.ok).toBe(true);
    expect(execCalls.some((c) => c.args[0] === 'pair' && c.args[1] === '192.168.11.20:41234')).toBe(
      true
    );

    const connStatus = await manager.adbConnect('192.168.11.20:38451');
    expect(connStatus.adbDevices).toEqual(['192.168.11.20:38451']);

    const cursorStatus = await manager.launchSeamlessCursor();
    expect(cursorStatus.cursorRunning).toBe(true);
    expect(cursorStatus.running).toBe(false);
    expect(spawnCalls[0].args).toContain('--no-video');
    expect(spawnCalls[0].args).toContain('--no-audio');
    expect(spawnCalls[0].args).toContain('--mouse=uhid');
    expect(spawnCalls[0].args).toContain('--keyboard=uhid');

    // 映像ミラーを起動すると UHID 専用カーソルは自動停止して排他切替される
    const mirrorStatus = await manager.launch();
    expect(mirrorStatus.running).toBe(true);
    expect(mirrorStatus.cursorRunning).toBe(false);

    const tcpRes = await manager.enableTcpip5555('192.168.11.20');
    expect(tcpRes.ok).toBe(true);
    expect(tcpRes.address).toBe('192.168.11.20:5555');

    const discStatus = await manager.adbDisconnect();
    expect(discStatus.adbDevices).toEqual([]);
    manager.shutdown();
  });

  it('LinkFlowServer Phase 3: /ws/phone-screen, /ws/pc-screen, GET /api/screen/pc/frame と 401 認証拒否', async () => {
    const tempRoot = createTempDir('linkflow-p3-srv-');
    const storageDir = path.join(tempRoot, 'store');
    const photosDir = path.join(tempRoot, 'photos');
    const downloadsDir = path.join(tempRoot, 'downloads');

    const security = new SecurityManager({
      storageDir,
      pcName: 'TEST-PC-P3',
      safeStorageOverride: null,
      defaultSettings: { photosDir, downloadsDir }
    });
    security.getOrCreateIdentity();

    const transfer = new TransferManager(() => security.getSettings());

    let requestedQuality: ScreenQuality = 'normal';
    const pcStreamer = new PcScreenStreamer({
      captureProvider: async (options) => {
        requestedQuality = options.maxWidth <= 960 ? 'low' : 'normal';
        return {
          width: options.maxWidth,
          height: 600,
          jpegBuffer: Buffer.from([0xff, 0xd8, 0xaa, 0xbb, 0xff, 0xd9])
        };
      }
    });

    const receivedPhoneFrames: Array<{ width: number; height: number; jpegBuffer: Buffer }> = [];
    const server = new LinkFlowServer({
      port: 0,
      host: '127.0.0.1',
      security,
      transfer,
      pcScreenStreamer: pcStreamer,
      callbacks: {
        onPhoneScreenFrame: (frame) => {
          receivedPhoneFrames.push(frame);
        }
      }
    });

    cleanups.push(async () => {
      pcStreamer.stop();
      await server.stop();
      fs.rmSync(tempRoot, { recursive: true, force: true });
    });

    const port = await server.start();
    const authToken = security.generateAuthToken();
    security.savePairedDevice({
      deviceId: 'android-p3-1',
      deviceName: 'Xperia Test',
      androidPort: 51821,
      androidCertFingerprint: 'AA:BB',
      tailscaleIp: null,
      lastLanIp: null,
      authToken,
      pairedAt: Date.now()
    });
    const authHeaders = { Authorization: `Bearer ${authToken}` };

    // 無認証は 401
    const unauthFrame = await pinnedHttpsGet(port, '/api/screen/pc/frame', {});
    expect(unauthFrame.statusCode).toBe(401);
    await expectWsRejected401(`wss://127.0.0.1:${port}/ws/phone-screen`);
    await expectWsRejected401(`wss://127.0.0.1:${port}/ws/pc-screen`);

    // 制御 WS で phone_screen_control / phone_control を受信できる
    const controlWs = await connectWs(`wss://127.0.0.1:${port}/ws`, authHeaders);
    cleanups.push(() => {
      if (controlWs.readyState === WebSocket.OPEN) controlWs.close();
    });
    const controlMessages: unknown[] = [];
    controlWs.on('message', (data) => {
      controlMessages.push(JSON.parse(data.toString('utf8')));
    });

    expect(server.sendWsPhoneScreenControl('start', 'low')).toBe(true);
    expect(server.sendWsPhoneControl({ action: 'tap', xRatio: 0.4, yRatio: 0.6 })).toBe(true);
    await waitForCondition(() => controlMessages.length >= 2);
    expect((controlMessages[0] as PhoneScreenControlMessage).action).toBe('start');
    expect((controlMessages[0] as PhoneScreenControlMessage).quality).toBe('low');
    expect((controlMessages[1] as PhoneControlWsMessage).action).toBe('tap');

    // /ws/phone-screen: スマホ画面バイナリフレームを受信できる
    const phoneScreenWs = await connectWs(`wss://127.0.0.1:${port}/ws/phone-screen`, authHeaders);
    cleanups.push(() => {
      if (phoneScreenWs.readyState === WebSocket.OPEN) phoneScreenWs.close();
    });
    const samplePhoneJpeg = Buffer.from([0xff, 0xd8, 0x11, 0x22, 0x33, 0xff, 0xd9]);
    phoneScreenWs.send(packScreenFrame(720, 1280, samplePhoneJpeg), { binary: true });
    await waitForCondition(() => receivedPhoneFrames.length === 1);
    expect(receivedPhoneFrames[0].width).toBe(720);
    expect(receivedPhoneFrames[0].height).toBe(1280);
    expect(Buffer.compare(receivedPhoneFrames[0].jpegBuffer, samplePhoneJpeg)).toBe(0);

    // /ws/pc-screen: PC 画面バイナリフレームを受信し、品質切替と切断停止を確認
    const pcScreenWs = await connectWs(`wss://127.0.0.1:${port}/ws/pc-screen`, authHeaders);
    const pcFrames: Buffer[] = [];
    pcScreenWs.on('message', (data) => {
      pcFrames.push(Buffer.isBuffer(data) ? data : Buffer.from(data as ArrayBuffer));
    });
    await waitForCondition(() => pcStreamer.isRunning() && pcFrames.length >= 1);
    const unpackedPc = unpackScreenFrame(pcFrames[0]);
    expect(unpackedPc).not.toBeNull();
    expect(unpackedPc!.height).toBe(600);

    pcScreenWs.send(JSON.stringify({ type: 'pc_screen_quality', quality: 'low' }));
    await waitForCondition(() => requestedQuality === 'low');

    pcScreenWs.close();
    await waitForCondition(() => !pcStreamer.isRunning());

    // HTTP 単発フレーム取得
    const singleFrameRes = await pinnedHttpsGet(port, '/api/screen/pc/frame?quality=low', authHeaders);
    expect(singleFrameRes.statusCode).toBe(200);
    expect(singleFrameRes.headers['content-type']).toBe('image/jpeg');
    expect(singleFrameRes.headers['x-screen-width']).toBe(String(SCREEN_QUALITY_PRESETS.low.maxWidth));
    expect(singleFrameRes.headers['x-screen-height']).toBe('600');
  });
});
