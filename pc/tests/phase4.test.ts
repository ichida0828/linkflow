import fs from 'node:fs';
import https from 'node:https';
import os from 'node:os';
import path from 'node:path';
import { afterEach, describe, expect, it } from 'vitest';
import { WebSocket } from 'ws';
import { AndroidHttpsClient } from '../electron/client';
import {
  parseTailscaleStatusJson,
  runConnectionDiagnostics
} from '../electron/discovery';
import {
  isValidCameraScanMode,
  isValidSeamlessCursorEvent,
  type CameraScanRequestMessage,
  type SeamlessCursorEventCommand,
  type SeamlessCursorEventMessage,
  type SeamlessCursorStateMessage
} from '../electron/protocol';
import {
  buildMouseReports,
  CONTROL_MSG_TYPE_INJECT_KEYCODE,
  CONTROL_MSG_TYPE_UHID_CREATE,
  CONTROL_MSG_TYPE_UHID_DESTROY,
  CONTROL_MSG_TYPE_UHID_INPUT,
  encodeInjectKeycode,
  encodeUhidCreate,
  encodeUhidDestroy,
  encodeUhidInput,
  HID_MOUSE_REPORT_DESC,
  HidKeyboardState,
  mapWinVkToHid,
  parseWmSizeOutput,
  PhoneCursorTracker,
  UHID_MOUSE_ID
} from '../electron/scrcpyUhidClient';
import {
  resolveSeamlessHotkeyAction,
  SeamlessCursorController,
  SeamlessUhidCursorService,
  type CursorShieldAdapter,
  type EdgeHookLike,
  type SeamlessCursorOverlayAdapter,
  type UhidSessionLike
} from '../electron/seamlessCursor';
import {
  buildWin32EdgeHookScript,
  parseWin32HookEventLine,
  type Win32HookEvent
} from '../electron/win32EdgeHook';
import {
  DEFAULT_SEAMLESS_CURSOR_HOTKEY,
  generateSelfSignedCert,
  SecurityManager
} from '../electron/security';
import { LinkFlowServer } from '../electron/server';
import { TransferManager } from '../electron/transfer';

function createTempDir(prefix: string): string {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

function pinnedHttpsPost(
  port: number,
  reqPath: string,
  headers: Record<string, string>,
  body: Buffer
): Promise<{ statusCode: number; body: string }> {
  return new Promise((resolve, reject) => {
    const req = https.request(
      {
        host: '127.0.0.1',
        port,
        method: 'POST',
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
            body: Buffer.concat(chunks).toString('utf8')
          });
        });
      }
    );
    req.on('error', reject);
    req.write(body);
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
        reject(new Error('条件待機がタイムアウトしました'));
      }
    }, 15);
  });
}

describe('Phase 4: シームレスカーソル・書類スキャン・接続診断テスト', () => {
  const cleanups: Array<() => Promise<void> | void> = [];

  afterEach(async () => {
    while (cleanups.length > 0) {
      const fn = cleanups.pop()!;
      await fn();
    }
  });

  it('protocol: isValidSeamlessCursorEvent と isValidCameraScanMode が仕様どおり検証する', () => {
    // 有効なシームレスカーソルイベント（type 有無両方）
    expect(isValidSeamlessCursorEvent({ action: 'move', dx: 12, dy: -8 })).toBe(true);
    expect(
      isValidSeamlessCursorEvent({
        type: 'seamless_cursor_event',
        action: 'click',
        button: 'left'
      })
    ).toBe(true);
    expect(isValidSeamlessCursorEvent({ action: 'click', button: 'right' })).toBe(true);
    expect(isValidSeamlessCursorEvent({ action: 'scroll', dy: 120 })).toBe(true);
    expect(isValidSeamlessCursorEvent({ action: 'text_input', text: 'こんにちは' })).toBe(true);
    expect(isValidSeamlessCursorEvent({ action: 'key', key: 'back' })).toBe(true);
    expect(isValidSeamlessCursorEvent({ action: 'key', key: 'home' })).toBe(true);
    expect(isValidSeamlessCursorEvent({ action: 'key', key: 'recents' })).toBe(true);
    expect(isValidSeamlessCursorEvent({ action: 'key', key: 'enter' })).toBe(true);
    expect(isValidSeamlessCursorEvent({ action: 'key', key: 'backspace' })).toBe(true);

    // 無効なシームレスカーソルイベント
    expect(isValidSeamlessCursorEvent(null)).toBe(false);
    expect(isValidSeamlessCursorEvent([])).toBe(false);
    expect(
      isValidSeamlessCursorEvent({ type: 'remote_input', action: 'move', dx: 1, dy: 2 })
    ).toBe(false);
    expect(isValidSeamlessCursorEvent({ action: 'move', dx: Number.NaN, dy: 0 })).toBe(false);
    expect(isValidSeamlessCursorEvent({ action: 'click', button: 'middle' })).toBe(false);
    expect(isValidSeamlessCursorEvent({ action: 'scroll', dy: Infinity })).toBe(false);
    expect(isValidSeamlessCursorEvent({ action: 'text_input', text: 'a'.repeat(16385) })).toBe(
      false
    );
    expect(isValidSeamlessCursorEvent({ action: 'key', key: 'win_d' })).toBe(false);
    expect(isValidSeamlessCursorEvent({ action: 'unknown' })).toBe(false);

    // CameraScanMode 検証
    expect(isValidCameraScanMode('photo')).toBe(true);
    expect(isValidCameraScanMode('document_bw')).toBe(true);
    expect(isValidCameraScanMode('document_pdf')).toBe(true);
    expect(isValidCameraScanMode('video')).toBe(false);
    expect(isValidCameraScanMode(null)).toBe(false);
  });

  it('SeamlessCursorController: hotkey_only / edge_dwell / edge_instant / exit 安全解除が正しく動作する', () => {
    const bounds = { x: 0, y: 0, width: 1920, height: 1080 };
    const overlayCalls: string[] = [];
    const stateChanges: Array<{ active: boolean; reason?: string }> = [];
    const emittedEvents: SeamlessCursorEventCommand[] = [];

    const fakeOverlay: SeamlessCursorOverlayAdapter = {
      show: (side) => overlayCalls.push(`show:${side}`),
      hide: () => overlayCalls.push('hide')
    };

    const controller = new SeamlessCursorController({
      enabled: true,
      triggerMode: 'hotkey_only',
      side: 'right',
      overlayAdapter: fakeOverlay,
      onStateChange: (status, reason) => {
        stateChanges.push({ active: status.active, reason });
      },
      onEvent: (cmd) => {
        emittedEvents.push(cmd);
      }
    });

    // 1. hotkey_only では画面端にいても自動発動しない
    expect(controller.handlePointerSample(1919, 500, bounds, 1000)).toBe(false);
    expect(controller.handlePointerSample(1919, 500, bounds, 2000)).toBe(false);
    expect(controller.isActive()).toBe(false);

    // トグル発動と Esc による安全解除
    expect(controller.toggle()).toBe(true);
    expect(controller.isActive()).toBe(true);
    expect(controller.emitEvent({ action: 'move', dx: 10, dy: -5 })).toBe(true);
    expect(controller.handleKeyInput('Escape')).toBe(true);
    expect(controller.isActive()).toBe(false);
    expect(controller.emitEvent({ action: 'move', dx: 1, dy: 1 })).toBe(false);

    // 2. edge_dwell (400ms 未満は発動せず、400ms 以上継続滞在で発動)
    controller.updateSettings({ triggerMode: 'edge_dwell', side: 'right' });
    expect(controller.handlePointerSample(1918, 300, bounds, 10000)).toBe(false);
    expect(controller.handlePointerSample(1919, 300, bounds, 10399)).toBe(false);
    expect(controller.isActive()).toBe(false);

    // 途中で端から離れると滞在計測がリセットされる
    expect(controller.handlePointerSample(1500, 300, bounds, 10410)).toBe(false);
    expect(controller.handlePointerSample(1919, 300, bounds, 10500)).toBe(false);
    expect(controller.handlePointerSample(1919, 300, bounds, 10850)).toBe(false);
    expect(controller.handlePointerSample(1919, 300, bounds, 10900)).toBe(true);
    expect(controller.isActive()).toBe(true);

    // 無効化で自動解除
    controller.updateSettings({ enabled: false });
    expect(controller.isActive()).toBe(false);

    // 3. edge_instant + 左端判定
    controller.updateSettings({ enabled: true, triggerMode: 'edge_instant', side: 'left' });
    expect(controller.handlePointerSample(2, 400, bounds, 20000)).toBe(false);
    expect(controller.handlePointerSample(1, 400, bounds, 20010)).toBe(true);
    expect(controller.isActive()).toBe(true);

    expect(controller.exit('ws_disconnected')).toBe(true);
    expect(controller.isActive()).toBe(false);
    expect(overlayCalls).toEqual([
      'show:right',
      'hide',
      'show:right',
      'hide',
      'show:left',
      'hide'
    ]);
    expect(emittedEvents).toEqual([{ action: 'move', dx: 10, dy: -5 }]);
    expect(stateChanges[stateChanges.length - 1]).toEqual({
      active: false,
      reason: 'ws_disconnected'
    });
  });

  it('discovery: parseTailscaleStatusJson と runConnectionDiagnostics が正しく結果を組み立てる', async () => {
    const validTsJson = JSON.stringify({
      BackendState: 'Running',
      Self: {
        HostName: 'my-win-pc',
        TailscaleIPs: ['100.64.0.10', 'fd7a:115c:a1e0::1'],
        OS: 'windows',
        Online: true
      },
      Peer: {
        'nodekey:1': {
          HostName: 'xperia-1-vi',
          TailscaleIPs: ['100.64.0.22', 'fd7a:115c:a1e0::2'],
          OS: 'android',
          Online: true
        },
        'nodekey:2': {
          HostName: 'offline-mac',
          TailscaleIPs: ['100.64.0.30'],
          OS: 'macos',
          Online: false
        }
      }
    });

    const parsedValid = parseTailscaleStatusJson(validTsJson);
    expect(parsedValid.available).toBe(true);
    expect(parsedValid.selfIp).toBe('100.64.0.10');
    expect(parsedValid.onlinePeers).toEqual([
      { hostName: 'xperia-1-vi', ip: '100.64.0.22', os: 'android', online: true }
    ]);

    const parsedStopped = parseTailscaleStatusJson(
      JSON.stringify({ BackendState: 'Stopped', Self: { TailscaleIPs: ['100.64.0.10'] } })
    );
    expect(parsedStopped.available).toBe(false);
    expect(parsedStopped.error).toBeDefined();

    const parsedBroken = parseTailscaleStatusJson('{invalid-json');
    expect(parsedBroken.available).toBe(false);
    expect(parsedBroken.onlinePeers).toEqual([]);

    // 接続診断（正常到達パターン）
    const fakeInterfaces = {
      'Wi-Fi': [{ address: '192.168.1.25', family: 'IPv4', internal: false }]
    } as unknown as NodeJS.Dict<os.NetworkInterfaceInfo[]>;

    const diagOk = await runConnectionDiagnostics({
      interfaces: fakeInterfaces,
      wifiGatewayResolver: async () => '192.168.43.1',
      tailscaleStatusRunner: async () => validTsJson,
      pairedDevice: {
        deviceId: 'android-diag-1',
        deviceName: 'Xperia 1 VI',
        androidPort: 51821,
        androidCertFingerprint: 'a'.repeat(64),
        tailscaleIp: '100.64.0.22',
        lastLanIp: '192.168.1.88',
        authToken: 'b'.repeat(64),
        pairedAt: 1000
      },
      serverListening: true,
      pcPort: 51820,
      healthChecker: async (host) => {
        if (host === '192.168.1.88') {
          return {
            service: 'linkflow',
            role: 'android',
            deviceId: 'android-diag-1',
            deviceName: 'Xperia 1 VI',
            protocolVersion: 1
          };
        }
        throw new Error('timeout');
      },
      now: () => 1733000000000
    });

    expect(diagOk.testedAt).toBe(1733000000000);
    expect(diagOk.checks).toHaveLength(5);
    expect(diagOk.checks.every((c) => c.ok)).toBe(true);
    expect(diagOk.summary).toContain('到達可能');

    // 接続診断（未ペアリング＋Tailscale CLI 失敗パターン）
    const diagNg = await runConnectionDiagnostics({
      interfaces: fakeInterfaces,
      wifiGatewayResolver: async () => null,
      tailscaleStatusRunner: async () => {
        throw new Error('tailscale not found');
      },
      pairedDevice: null,
      serverListening: true
    });
    expect(diagNg.checks.find((c) => c.name.includes('Tailscale'))?.ok).toBe(false);
    expect(diagNg.checks.find((c) => c.name.includes('Android'))?.ok).toBe(false);
    expect(diagNg.summary).toContain('到達できません');
  });

  it('LinkFlowServer & AndroidHttpsClient Phase 4: WS 送信・X-Scan-Request-Id 伝搬・POST /api/camera/scan', async () => {
    const tempRoot = createTempDir('linkflow-p4-srv-');
    const storageDir = path.join(tempRoot, 'store');
    const photosDir = path.join(tempRoot, 'photos');
    const downloadsDir = path.join(tempRoot, 'downloads');

    const security = new SecurityManager({
      storageDir,
      pcName: 'TEST-PC-P4',
      safeStorageOverride: null,
      defaultSettings: { photosDir, downloadsDir }
    });
    security.getOrCreateIdentity();

    const transfer = new TransferManager(() => security.getSettings(), {
      copyImageToClipboard: () => false,
      showNotification: () => {}
    });

    const receivedUploads: Array<{
      transferId: string;
      fileName: string;
      scanRequestId: string | null | undefined;
      savedPath: string;
    }> = [];

    const server = new LinkFlowServer({
      port: 0,
      host: '127.0.0.1',
      security,
      transfer,
      callbacks: {
        onFileReceived: (info) => {
          receivedUploads.push({
            transferId: info.transferId,
            fileName: info.fileName,
            scanRequestId: info.scanRequestId,
            savedPath: info.result.savedPath
          });
        }
      }
    });

    cleanups.push(async () => {
      await server.stop();
      fs.rmSync(tempRoot, { recursive: true, force: true });
    });

    const port = await server.start();
    const authToken = security.generateAuthToken();
    security.savePairedDevice({
      deviceId: 'android-p4',
      deviceName: 'Xperia 1 VI',
      androidPort: 51821,
      androidCertFingerprint: 'a'.repeat(64),
      tailscaleIp: null,
      lastLanIp: null,
      authToken,
      pairedAt: Date.now()
    });
    const authHeaders = { Authorization: `Bearer ${authToken}` };

    // 1. WS Phase 4 メッセージ送信検証
    const ws = await connectWs(`wss://127.0.0.1:${port}/ws`, authHeaders);
    cleanups.push(() => {
      if (ws.readyState === WebSocket.OPEN) ws.close();
    });

    const receivedWsMessages: unknown[] = [];
    ws.on('message', (data) => {
      receivedWsMessages.push(JSON.parse(data.toString('utf8')));
    });

    expect(server.sendWsSeamlessCursorState(true, 'right')).toBe(true);
    expect(server.sendWsSeamlessCursorEvent({ action: 'move', dx: 12, dy: -8 })).toBe(true);
    expect(server.sendWsSeamlessCursorEvent({ action: 'key', key: 'back' })).toBe(true);
    expect(server.sendWsCameraScanRequest('scan-req-001', 'document_pdf')).toBe(true);

    // 不正イベントは送信されない
    expect(
      server.sendWsSeamlessCursorEvent({ action: 'key', key: 'invalid' as never })
    ).toBe(false);
    expect(server.sendWsCameraScanRequest('', 'photo')).toBe(false);

    await waitForCondition(() => receivedWsMessages.length >= 4);
    expect(receivedWsMessages[0] as SeamlessCursorStateMessage).toEqual({
      type: 'seamless_cursor_state',
      active: true,
      side: 'right'
    });
    expect(receivedWsMessages[1] as SeamlessCursorEventMessage).toEqual({
      type: 'seamless_cursor_event',
      action: 'move',
      dx: 12,
      dy: -8
    });
    expect(receivedWsMessages[2] as SeamlessCursorEventMessage).toEqual({
      type: 'seamless_cursor_event',
      action: 'key',
      key: 'back'
    });
    expect(receivedWsMessages[3] as CameraScanRequestMessage).toEqual({
      type: 'camera_scan_request',
      requestId: 'scan-req-001',
      mode: 'document_pdf'
    });

    // 2. POST /api/upload で X-Scan-Request-Id が onFileReceived に伝搬する
    const pdfBytes = Buffer.from('%PDF-1.4\n%LinkFlowScanTest\n');
    const uploadRes = await pinnedHttpsPost(
      port,
      '/api/upload',
      {
        Authorization: `Bearer ${authToken}`,
        'Content-Type': 'application/octet-stream',
        'X-Transfer-Id': 'tx-scan-1',
        'X-File-Name': encodeURIComponent('scanned_doc.pdf'),
        'X-Mime-Type': 'application/pdf',
        'X-Transfer-Kind': 'file',
        'X-Scan-Request-Id': 'scan-req-001',
        'Content-Length': String(pdfBytes.length)
      },
      pdfBytes
    );
    expect(uploadRes.statusCode).toBe(200);
    expect(receivedUploads).toHaveLength(1);
    expect(receivedUploads[0].scanRequestId).toBe('scan-req-001');
    expect(receivedUploads[0].fileName).toBe('scanned_doc.pdf');

    // 3. AndroidHttpsClient.requestCameraScan (POST /api/camera/scan)
    const androidCert = generateSelfSignedCert('mock-android-p4');
    const capturedRequests: Array<{ url: string; body: string }> = [];
    const mockAndroid = https.createServer(
      { cert: androidCert.certPem, key: androidCert.keyPem },
      (req, res) => {
        const chunks: Buffer[] = [];
        req.on('data', (c: Buffer) => chunks.push(c));
        req.on('end', () => {
          const body = Buffer.concat(chunks).toString('utf8');
          capturedRequests.push({ url: req.url ?? '', body });
          if (req.url === '/api/camera/scan') {
            const parsed = JSON.parse(body) as { requestId: string };
            res.writeHead(200, { 'Content-Type': 'application/json' });
            res.end(JSON.stringify({ ok: true, requestId: parsed.requestId }));
            return;
          }
          res.writeHead(404);
          res.end();
        });
      }
    );

    await new Promise<void>((resolve) => mockAndroid.listen(0, '127.0.0.1', resolve));
    cleanups.push(() => new Promise<void>((resolve) => mockAndroid.close(() => resolve())));
    const androidPort = (mockAndroid.address() as { port: number }).port;

    const client = new AndroidHttpsClient({
      expectedCertFingerprint: androidCert.certFingerprint,
      authToken
    });
    const scanRes = await client.requestCameraScan(
      '127.0.0.1',
      androidPort,
      'scan-http-1',
      'document_bw'
    );
    expect(scanRes).toEqual({ ok: true, requestId: 'scan-http-1' });
    expect(capturedRequests).toHaveLength(1);
    expect(capturedRequests[0].url).toBe('/api/camera/scan');
    expect(JSON.parse(capturedRequests[0].body)).toEqual({
      type: 'camera_scan_request',
      requestId: 'scan-http-1',
      mode: 'document_bw'
    });
  });

  it('SecurityManager: Phase 4 設定既定値と正規化バリデーションが動作する', () => {
    const tempDir = createTempDir('linkflow-p4-sec-');
    cleanups.push(() => fs.rmSync(tempDir, { recursive: true, force: true }));

    const manager = new SecurityManager({
      storageDir: tempDir,
      safeStorageOverride: null
    });

    const defaults = manager.getSettings();
    expect(defaults.seamlessCursorEnabled).toBe(true);
    expect(defaults.seamlessCursorTriggerMode).toBe('edge_instant');
    expect(defaults.seamlessCursorHotkey).toBe(DEFAULT_SEAMLESS_CURSOR_HOTKEY);
    expect(defaults.seamlessCursorSide).toBe('right');
    expect(defaults.seamlessCursorBackend).toBe('scrcpy_uhid');
    expect(defaults.wirelessAdbAddress).toBe('');

    // 正常更新（旧 accessibility 指定も scrcpy_uhid に一本化される）
    const updated = manager.updateSettings({
      seamlessCursorEnabled: false,
      seamlessCursorTriggerMode: 'edge_dwell',
      seamlessCursorHotkey: 'Alt+Shift+Right',
      seamlessCursorSide: 'left',
      seamlessCursorBackend: 'accessibility' as never,
      wirelessAdbAddress: '  192.168.11.20:5555  '
    });
    expect(updated.seamlessCursorEnabled).toBe(false);
    expect(updated.seamlessCursorTriggerMode).toBe('edge_dwell');
    expect(updated.seamlessCursorHotkey).toBe('Alt+Shift+Right');
    expect(updated.seamlessCursorSide).toBe('left');
    expect(updated.seamlessCursorBackend).toBe('scrcpy_uhid');
    expect(updated.wirelessAdbAddress).toBe('192.168.11.20:5555');

    // 不正値・空文字は安全に既定値へ正規化される
    const normalized = manager.updateSettings({
      seamlessCursorTriggerMode: 'invalid_mode' as never,
      seamlessCursorSide: 'top' as never,
      seamlessCursorBackend: 'invalid_backend' as never,
      seamlessCursorHotkey: '   '
    });
    expect(normalized.seamlessCursorTriggerMode).toBe('edge_instant');
    expect(normalized.seamlessCursorSide).toBe('right');
    expect(normalized.seamlessCursorBackend).toBe('scrcpy_uhid');
    expect(normalized.seamlessCursorHotkey).toBe(DEFAULT_SEAMLESS_CURSOR_HOTKEY);
  });

  it('scrcpyUhidClient: UHID パケットエンコード・HID マウス分割・キーボード状態・wm size 解析', () => {
    // 1. TYPE_UHID_CREATE (12)
    const createBuf = encodeUhidCreate(UHID_MOUSE_ID, 0x046d, 0xc001, 'LinkFlow', HID_MOUSE_REPORT_DESC);
    expect(createBuf.readUInt8(0)).toBe(CONTROL_MSG_TYPE_UHID_CREATE);
    expect(createBuf.readUInt16BE(1)).toBe(UHID_MOUSE_ID);
    expect(createBuf.readUInt16BE(3)).toBe(0x046d);
    expect(createBuf.readUInt16BE(5)).toBe(0xc001);
    expect(createBuf.readUInt8(7)).toBe(8);
    expect(createBuf.subarray(8, 16).toString('utf8')).toBe('LinkFlow');
    expect(createBuf.readUInt16BE(16)).toBe(HID_MOUSE_REPORT_DESC.length);
    expect(Buffer.compare(createBuf.subarray(18), HID_MOUSE_REPORT_DESC)).toBe(0);

    // 2. TYPE_UHID_INPUT (13) & TYPE_UHID_DESTROY (14) & TYPE_INJECT_KEYCODE (0)
    const inputBuf = encodeUhidInput(2, Buffer.from([1, 2, 3, 4]));
    expect(inputBuf.readUInt8(0)).toBe(CONTROL_MSG_TYPE_UHID_INPUT);
    expect(inputBuf.readUInt16BE(1)).toBe(2);
    expect(inputBuf.readUInt16BE(3)).toBe(4);
    expect([...inputBuf.subarray(5)]).toEqual([1, 2, 3, 4]);

    const destroyBuf = encodeUhidDestroy(1);
    expect([...destroyBuf]).toEqual([CONTROL_MSG_TYPE_UHID_DESTROY, 0x00, 0x01]);

    const keyBuf = encodeInjectKeycode(0, 4, 1, 2);
    expect(keyBuf.length).toBe(14);
    expect(keyBuf.readUInt8(0)).toBe(CONTROL_MSG_TYPE_INJECT_KEYCODE);
    expect(keyBuf.readUInt8(1)).toBe(0);
    expect(keyBuf.readInt32BE(2)).toBe(4);
    expect(keyBuf.readInt32BE(6)).toBe(1);
    expect(keyBuf.readInt32BE(10)).toBe(2);

    // 3. buildMouseReports: dx=300, dy=-200 -> 127 チャンク分割
    const reports = buildMouseReports(0x01, 300, -200, 1, 0);
    expect(reports.length).toBe(3);
    const totalDx = reports.reduce((s, b) => s + b.readInt8(1), 0);
    const totalDy = reports.reduce((s, b) => s + b.readInt8(2), 0);
    expect(totalDx).toBe(300);
    expect(totalDy).toBe(-200);
    expect(reports[0].readUInt8(0)).toBe(0x01);
    expect(reports[0].readInt8(3)).toBe(1);
    expect(reports[1].readInt8(3)).toBe(0);

    // ボタンのみ（0 移動）も 1 レポート生成
    const clickOnly = buildMouseReports(0x02, 0, 0);
    expect(clickOnly).toHaveLength(1);
    expect([...clickOnly[0]]).toEqual([0x02, 0, 0, 0, 0]);

    // 4. mapWinVkToHid & HidKeyboardState
    expect(mapWinVkToHid(0x41)).toEqual({ usage: 0x04 }); // 'A'
    expect(mapWinVkToHid(0xf3)).toEqual({ usage: 0x35 }); // 半角/全角
    expect(mapWinVkToHid(0x1c)).toEqual({ usage: 0x8a }); // 変換
    expect(mapWinVkToHid(0xa2)).toEqual({ modifierBit: 0x01 }); // Left Ctrl

    const kb = new HidKeyboardState();
    const rCtrlDown = kb.applyKey(0xa2, true)!;
    expect(rCtrlDown[0]).toBe(0x01);
    const rADown = kb.applyKey(0x41, true)!;
    expect(rADown[0]).toBe(0x01);
    expect(rADown[2]).toBe(0x04);
    // リピート押下は無視
    expect(kb.applyKey(0x41, true)).toBeNull();
    const rReset = kb.reset();
    expect([...rReset]).toEqual([0, 0, 0, 0, 0, 0, 0, 0]);

    // 5. parseWmSizeOutput
    expect(parseWmSizeOutput('Physical size: 1080x2340\n')).toEqual({ width: 1080, height: 2340 });
    expect(
      parseWmSizeOutput('Physical size: 1644x3840\nOverride size: 1096x2560\n')
    ).toEqual({ width: 1096, height: 2560 });
    expect(parseWmSizeOutput('invalid')).toBeNull();
  });

  it('PhoneCursorTracker: 右端・左端進入と反対端での同一高さシームレス復帰', () => {
    const tracker = new PhoneCursorTracker({
      displayWidth: 1080,
      displayHeight: 2340,
      returnOvershootPx: 18
    });

    // PC 右端から高さ 50% で進入
    const calMoves = tracker.enterFromPcEdge('right', 0.5);
    expect(calMoves).toHaveLength(2);
    expect(calMoves[0].dx).toBeLessThan(-1080);
    expect(calMoves[1]).toEqual({ dx: 12, dy: 1170 });
    expect(tracker.getPosition()).toEqual({ x: 12, y: 1170 });

    // Xperia 内を右→下に移動
    const m1 = tracker.applyMove(200, 117);
    expect(m1.returnedToPc).toBe(false);
    expect(tracker.getPosition()).toEqual({ x: 212, y: 1287 });

    // 左端まで戻す（ちょうど 0 到達ではまだ復帰しない）
    const m2 = tracker.applyMove(-212, 0);
    expect(m2.returnedToPc).toBe(false);

    // 少しの接触（10px < 18px）では戻らず、さらに押し込むと PC へ復帰
    const m3 = tracker.applyMove(-10, 0);
    expect(m3.returnedToPc).toBe(false);
    const m4 = tracker.applyMove(-10, 0);
    expect(m4.returnedToPc).toBe(true);
    expect(m4.returnYRatio).toBeCloseTo(1287 / 2340, 4);

    // 左端配置の対称ケース
    tracker.enterFromPcEdge('left', 0.25);
    expect(tracker.getPosition()).toEqual({ x: 1068, y: 585 });
    expect(tracker.applyMove(12, 0).returnedToPc).toBe(false);
    const backLeft = tracker.applyMove(25, 0);
    expect(backLeft.returnedToPc).toBe(true);
    expect(backLeft.returnYRatio).toBeCloseTo(585 / 2340, 4);
  });

  it('win32EdgeHook: スクリプト要件と JSON 行パーサ、SeamlessUhidCursorService 往復フローを検証', async () => {
    const script = buildWin32EdgeHookScript();
    expect(script).toContain('WH_MOUSE_LL');
    expect(script).toContain('WH_KEYBOARD_LL');
    expect(script).toContain('SetProcessDpiAwarenessContext');
    expect(script).toContain('BlockingCollection');
    expect(script).toContain('0x1B');
    expect(script).toContain('LLMHF_INJECTED');

    expect(
      parseWin32HookEventLine(
        '{"event":"edge_enter","yRatio":0.4,"anchorX":960,"anchorY":540,"vLeft":0,"vTop":0,"vWidth":1920,"vHeight":1080}'
      )
    ).toEqual({
      event: 'edge_enter',
      yRatio: 0.4,
      anchorX: 960,
      anchorY: 540,
      vLeft: 0,
      vTop: 0,
      vWidth: 1920,
      vHeight: 1080
    });
    expect(parseWin32HookEventLine('{"event":"move","dx":15,"dy":-4}')).toEqual({
      event: 'move',
      dx: 15,
      dy: -4
    });
    expect(parseWin32HookEventLine('{"event":"mouse_button","button":"right","down":true}')).toEqual({
      event: 'mouse_button',
      button: 'right',
      down: true
    });
    expect(parseWin32HookEventLine('{"event":"escape"}')).toEqual({ event: 'escape' });
    expect(parseWin32HookEventLine('garbage')).toBeNull();

    // モック接続・モックフックでシームレス進入→操作→左端復帰→Esc安全復帰を検証
    const tempDir = createTempDir('linkflow-p4-svc-');
    cleanups.push(() => fs.rmSync(tempDir, { recursive: true, force: true }));
    const security = new SecurityManager({ storageDir: tempDir, safeStorageOverride: null });

    const deltas: Array<{ dx: number; dy: number }> = [];
    const shieldEvents: string[] = [];
    const releases: Array<{ x: number; y: number }> = [];
    let emitHook!: (ev: Win32HookEvent) => void;
    let connected = false;

    const fakeSession: UhidSessionLike = {
      isConnected: () => connected,
      getSerial: () => '192.168.11.20:5555',
      getDisplaySize: () => ({ width: 1080, height: 2340 }),
      connect: async () => {
        connected = true;
        return { width: 1080, height: 2340 };
      },
      sendMouseDelta: (dx, dy) => deltas.push({ dx, dy }),
      setMouseButton: () => {},
      sendMouseWheel: () => {},
      sendKey: () => {},
      releaseAllInputs: () => shieldEvents.push('releaseAll'),
      disconnect: async () => {
        connected = false;
      }
    };

    const fakeHook: EdgeHookLike = {
      isRunning: () => connected,
      start: async () => {},
      configure: () => {},
      capture: () =>
        emitHook({
          event: 'captured',
          yRatio: 0.5,
          anchorX: 960,
          anchorY: 540,
          vLeft: 0,
          vTop: 0,
          vWidth: 1920,
          vHeight: 1080
        }),
      release: (x, y) => releases.push({ x, y }),
      stop: async () => {}
    };

    const fakeShield: CursorShieldAdapter = {
      showAtPhysicalPoint: (ax, ay, side) => shieldEvents.push(`show:${ax},${ay},${side}`),
      hide: () => shieldEvents.push('hide')
    };

    const service = new SeamlessUhidCursorService({
      getSettings: () => security.getSettings(),
      shieldAdapter: fakeShield,
      sessionFactory: () => fakeSession,
      hookFactory: ({ onEvent }) => {
        emitHook = onEvent;
        return fakeHook;
      }
    });

    const standbyStatus = await service.startStandby({
      serial: '192.168.11.20:5555',
      adbCommand: 'adb.exe',
      scrcpyServerPath: 'scrcpy-server'
    });
    expect(standbyStatus.standby).toBe(true);
    expect(standbyStatus.active).toBe(false);

    // PC 右端の高さ 50% を越えて Xperia へ進入
    emitHook({
      event: 'edge_enter',
      yRatio: 0.5,
      anchorX: 960,
      anchorY: 540,
      vLeft: 0,
      vTop: 0,
      vWidth: 1920,
      vHeight: 1080
    });
    expect(service.getStatus().active).toBe(true);
    expect(shieldEvents).toContain('show:960,540,right');

    // Xperia 左端から左へ押し戻して PC へ自動復帰（standby は維持）
    emitHook({ event: 'move', dx: -40, dy: 0 });
    expect(service.getStatus().active).toBe(false);
    expect(service.getStatus().standby).toBe(true);
    expect(releases).toEqual([{ x: 1906, y: 540 }]);

    // Esc フェイルセーフでも安全復帰
    expect(service.enterNow()).toBe(true);
    expect(service.getStatus().active).toBe(true);
    emitHook({ event: 'escape' });
    expect(service.getStatus().active).toBe(false);
    expect(service.getStatus().standby).toBe(true);

    await service.stopStandby();
    expect(service.getStatus().standby).toBe(false);
  });

  it('resolveSeamlessHotkeyAction はトリガー方式・待機・アクティブ状態に応じてホットキー動作を決定する', () => {
    expect(resolveSeamlessHotkeyAction({ standby: false, active: false }, 'edge_instant')).toBe(
      'start_standby'
    );
    expect(resolveSeamlessHotkeyAction({ standby: true, active: false }, 'edge_instant')).toBe(
      'stop_standby'
    );
    expect(resolveSeamlessHotkeyAction({ standby: true, active: true }, 'edge_instant')).toBe(
      'exit_to_pc'
    );

    expect(resolveSeamlessHotkeyAction({ standby: false, active: false }, 'edge_dwell')).toBe(
      'start_standby'
    );
    expect(resolveSeamlessHotkeyAction({ standby: true, active: false }, 'edge_dwell')).toBe(
      'stop_standby'
    );

    expect(resolveSeamlessHotkeyAction({ standby: false, active: false }, 'hotkey_only')).toBe(
      'start_and_enter'
    );
    expect(resolveSeamlessHotkeyAction({ standby: true, active: false }, 'hotkey_only')).toBe(
      'enter_now'
    );
    expect(resolveSeamlessHotkeyAction({ standby: true, active: true }, 'hotkey_only')).toBe(
      'exit_to_pc'
    );
  });
});
