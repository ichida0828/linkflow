import fs from 'node:fs';
import https from 'node:https';
import os from 'node:os';
import path from 'node:path';
import tls from 'node:tls';
import { afterEach, describe, expect, it } from 'vitest';
import { WebSocket } from 'ws';
import { AndroidHttpsClient } from '../electron/client';
import { ClipboardSyncManager, type ClipboardAdapter } from '../electron/clipboardSync';
import {
  formatTrayTooltip,
  LowBatteryMonitor,
  NotificationMirrorManager
} from '../electron/phase2Features';
import {
  CLIPBOARD_IMAGE_MAX_BYTES,
  hashClipboardBuffer,
  hashClipboardText,
  isValidRemoteInput,
  type RemoteInputCommand
} from '../electron/protocol';
import { PassThrough } from 'node:stream';
import {
  buildPowerShellWorkerScript,
  encodeWorkerCommand,
  InvalidRemoteInputError,
  PowerShellRemoteInputRunner,
  RemoteControlManager,
  RemotePowerControlDisabledError,
  type RemoteInputRunner,
  type RemoteWorkerProcessLike
} from '../electron/remoteControl';
import {
  computeCertFingerprintFromDer,
  generateSelfSignedCert,
  SecurityManager
} from '../electron/security';
import { LinkFlowServer } from '../electron/server';
import { TransferManager } from '../electron/transfer';
import type { AppSettings } from '../electron/types';

function createDefaultSettings(overrides: Partial<AppSettings> = {}): AppSettings {
  return {
    photosDir: 'C:\\Photos',
    downloadsDir: 'C:\\Downloads',
    autoCopyReceivedImages: true,
    openAtLogin: true,
    edgeDropEnabled: true,
    edgeDropSide: 'right',
    edgeDropVerticalPos: 50,
    edgeDropHeight: 180,
    relayEnabled: true,
    relayUrl: '',
    adbSilentInstall: false,
    hotkeyEnabled: true,
    hotkey: 'CommandOrControl+Shift+S',
    meteredSyncMode: 'thumbnail_only',
    clipboardSyncEnabled: true,
    notificationMirrorEnabled: true,
    privacyMode: false,
    onboardingShown: false,
    autoCopyOtp: true,
    lowBatteryNotifyEnabled: true,
    allowRemotePowerControl: true,
    scrcpyPath: '',
    scrcpyAudioEnabled: false,
    seamlessCursorEnabled: true,
    seamlessCursorTriggerMode: 'hotkey_only',
    seamlessCursorHotkey: 'CommandOrControl+Alt+Right',
    seamlessCursorSide: 'right',
    seamlessCursorBackend: 'scrcpy_uhid',
    wirelessAdbAddress: '',
    ...overrides
  };
}

function createFakeClipboardAdapter(): {
  adapter: ClipboardAdapter;
  setText: (t: string) => void;
  setPng: (b: Buffer | null) => void;
  getText: () => string;
  getPng: () => Buffer | null;
} {
  let currentText = '';
  let currentPng: Buffer | null = null;
  return {
    adapter: {
      readText: () => currentText,
      writeText: (text: string) => {
        currentText = text;
      },
      readImagePng: () => currentPng,
      writeImagePng: (pngBuffer: Buffer) => {
        currentPng = Buffer.from(pngBuffer);
      }
    },
    setText: (t: string) => {
      currentText = t;
    },
    setPng: (b: Buffer | null) => {
      currentPng = b ? Buffer.from(b) : null;
    },
    getText: () => currentText,
    getPng: () => currentPng
  };
}

function pinnedHttpsRequest(
  port: number,
  expectedFingerprint: string,
  method: 'GET' | 'POST',
  reqPath: string,
  headers: Record<string, string>,
  body?: Buffer
): Promise<{ statusCode: number; body: string }> {
  return new Promise((resolve, reject) => {
    const req = https.request(
      {
        host: '127.0.0.1',
        port,
        method,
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

    req.on('socket', (sock: tls.TLSSocket) => {
      sock.once('secureConnect', () => {
        const fp = computeCertFingerprintFromDer(Buffer.from(sock.getPeerCertificate(true).raw));
        if (fp !== expectedFingerprint) {
          req.destroy(new Error('テスト側ピンニング検証エラー'));
        }
      });
    });

    req.on('error', reject);
    if (body) req.write(body);
    req.end();
  });
}

describe('Phase 2: プロトコル・クリップボード同期・通知・リモコン・結合テスト', () => {
  const cleanups: Array<() => Promise<void> | void> = [];

  afterEach(async () => {
    while (cleanups.length > 0) {
      const fn = cleanups.pop()!;
      await fn();
    }
  });

  it('protocol: SHA-256 ハッシュと remote_input バリデーションが仕様どおりに動作する', () => {
    const hText = hashClipboardText('こんにちはLinkFlow');
    expect(hText).toMatch(/^[0-9a-f]{64}$/);
    expect(hText).toBe(hashClipboardBuffer(Buffer.from('こんにちはLinkFlow', 'utf8')));

    // 有効なコマンド（WS 形式・REST 形式）
    expect(isValidRemoteInput({ type: 'remote_input', action: 'mouse_move', dx: 12, dy: -8 })).toBe(true);
    expect(isValidRemoteInput({ action: 'mouse_click', button: 'left', doubleClick: false })).toBe(true);
    expect(isValidRemoteInput({ action: 'mouse_button', button: 'left', down: true })).toBe(true);
    expect(isValidRemoteInput({ action: 'mouse_button', button: 'right', down: false })).toBe(true);
    expect(isValidRemoteInput({ action: 'mouse_scroll', dx: 0, dy: -120 })).toBe(true);
    expect(isValidRemoteInput({ action: 'text_input', text: '日本語入力テスト🌸' })).toBe(true);
    expect(isValidRemoteInput({ action: 'key_press', key: 'win_d' })).toBe(true);
    expect(isValidRemoteInput({ action: 'media', command: 'play_pause' })).toBe(true);
    expect(isValidRemoteInput({ action: 'power', command: 'lock' })).toBe(true);

    // 無効なコマンド
    expect(isValidRemoteInput(null)).toBe(false);
    expect(isValidRemoteInput({ type: 'other', action: 'mouse_move', dx: 1, dy: 1 })).toBe(false);
    expect(isValidRemoteInput({ action: 'mouse_move', dx: Number.NaN, dy: 0 })).toBe(false);
    expect(isValidRemoteInput({ action: 'mouse_click', button: 'invalid' })).toBe(false);
    expect(isValidRemoteInput({ action: 'mouse_button', button: 'left', down: 'true' })).toBe(false);
    expect(isValidRemoteInput({ action: 'mouse_button', button: 'invalid', down: true })).toBe(false);
    expect(isValidRemoteInput({ action: 'key_press', key: 'format_c' })).toBe(false);
    expect(isValidRemoteInput({ action: 'media', command: 'eject' })).toBe(false);
    expect(isValidRemoteInput({ action: 'power', command: 'shutdown' })).toBe(false);
    expect(isValidRemoteInput({ action: 'unknown' })).toBe(false);
  });

  it('clipboardSync: テキスト/PNG送受信・3秒ループ防止クールダウン・従量回線画像抑制が動作する', async () => {
    let nowMs = 1_000_000;
    let metered = false;
    let settings = createDefaultSettings({ meteredSyncMode: 'manual_only' });
    const fakeClip = createFakeClipboardAdapter();
    const sentTexts: Array<{ text: string; hash: string }> = [];
    const sentImages: Array<{ buf: Buffer; hash: string }> = [];

    const manager = new ClipboardSyncManager(
      {
        getSettings: () => settings,
        isMetered: () => metered,
        sendTextToAndroid: async (text, hash) => {
          sentTexts.push({ text, hash });
          return true;
        },
        sendImageToAndroid: async (buf, hash) => {
          sentImages.push({ buf, hash });
          return true;
        }
      },
      {
        adapter: fakeClip.adapter,
        now: () => nowMs,
        makeImagePreviewDataUrl: (buf) => `data:image/png;base64,${buf.toString('base64')}`
      }
    );

    manager.captureBaseline();

    // 1. PC 側テキスト変化 -> 送信される
    fakeClip.setText('PCからのテキスト');
    await manager.pollOnce();
    expect(sentTexts).toHaveLength(1);
    expect(sentTexts[0].text).toBe('PCからのテキスト');

    // 2. Android から受信適用 -> クリップボード反映＆3秒間はループ送信されない
    const androidText = 'スマホから受信したテキスト';
    const androidHash = hashClipboardText(androidText);
    const applyRes = manager.applyRemoteText(androidText, androidHash, 'android');
    expect(applyRes.applied).toBe(true);
    expect(fakeClip.getText()).toBe(androidText);

    nowMs += 500;
    await manager.pollOnce();
    expect(sentTexts).toHaveLength(1);

    // 3秒未満で別のテキスト経由後に同じテキストに戻してもクールダウンで無視される
    nowMs += 500; // +1000ms (< 3000ms)
    fakeClip.setText('一時コピー');
    await manager.pollOnce();
    expect(sentTexts).toHaveLength(2);

    nowMs += 500; // +1500ms (< 3000ms)
    fakeClip.setText(androidText);
    await manager.pollOnce();
    expect(sentTexts).toHaveLength(2);

    // 3秒経過後に別のテキストから再度コピーされた場合は送信される
    nowMs += 2000; // +3500ms (>= 3000ms)
    fakeClip.setText('別の文字');
    await manager.pollOnce();
    fakeClip.setText(androidText);
    await manager.pollOnce();
    expect(sentTexts).toHaveLength(4);

    // 3. PNG 画像受信・送信と従量回線時の自動送信抑制
    const pngSample = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x01, 0x02]);
    const pngApplied = manager.applyRemoteImage(pngSample, hashClipboardBuffer(pngSample), 'android');
    expect(pngApplied.applied).toBe(true);
    expect(fakeClip.getPng()).toEqual(pngSample);

    // 従量回線 + manual_only では新しい画像が自動送信されない
    metered = true;
    fakeClip.setPng(Buffer.from([0x89, 0x50, 0x4e, 0x47, 0xaa, 0xbb]));
    await manager.pollOnce();
    expect(sentImages).toHaveLength(0);

    // 非従量回線なら画像送信される
    metered = false;
    fakeClip.setPng(Buffer.from([0x89, 0x50, 0x4e, 0x47, 0xcc, 0xdd]));
    await manager.pollOnce();
    expect(sentImages).toHaveLength(1);

    // 履歴上限 20 件チェック
    for (let i = 0; i < 25; i++) {
      fakeClip.setText(`履歴テスト-${i}`);
      await manager.pollOnce();
    }
    expect(manager.getHistory().length).toBe(20);
  });

  it('notificationMirror: OTP 自動コピーとプライバシーモードマスクが正しく動作する', () => {
    let settings = createDefaultSettings({ privacyMode: false, autoCopyOtp: true });
    const copiedOtps: string[] = [];
    const osNotifs: Array<{ title: string; body: string }> = [];

    const mirror = new NotificationMirrorManager({
      getSettings: () => settings,
      copyOtp: (code) => copiedOtps.push(code),
      notify: (title, body) => osNotifs.push({ title, body })
    });

    // 1. 通常モード + OTP あり
    mirror.handlePosted({
      type: 'notification_posted',
      key: 'k1',
      packageName: 'com.google.android.apps.messaging',
      appName: 'メッセージ',
      title: '認証',
      text: '確認コードは 482910 です',
      otpCode: '482910',
      canReply: false,
      postedAt: 1000
    });
    expect(copiedOtps).toEqual(['482910']);
    expect(osNotifs[0].title).toBe('メッセージ: 認証');
    expect(osNotifs[0].body).toContain('確認コードは 482910 です');

    // 2. プライバシーモード ON + OTP なし -> 本文非表示、OTP コピーなし
    settings = createDefaultSettings({ privacyMode: true, autoCopyOtp: true });
    osNotifs.length = 0;
    mirror.handlePosted({
      type: 'notification_posted',
      key: 'k2',
      packageName: 'jp.naver.line.android',
      appName: 'LINE',
      title: '田中',
      text: '秘密のメッセージ',
      otpCode: null,
      canReply: true,
      postedAt: 2000
    });
    expect(copiedOtps).toEqual(['482910']);
    expect(osNotifs).toEqual([
      { title: 'LinkFlow', body: '[プライバシーモード] 新しい通知があります' }
    ]);

    // 3. プライバシーモード ON + OTP あり -> 本文もコードも隠して自動コピー＆専用通知
    osNotifs.length = 0;
    mirror.handlePosted({
      type: 'notification_posted',
      key: 'k3',
      packageName: 'com.bank',
      appName: '銀行アプリ',
      title: 'ワンタイムパスワード',
      text: 'OTP: 991122',
      otpCode: '991122',
      canReply: false,
      postedAt: 3000
    });
    expect(copiedOtps).toEqual(['482910', '991122']);
    expect(osNotifs).toEqual([
      { title: 'LinkFlow', body: '[プライバシーモード] 新しい通知があります' },
      { title: 'LinkFlow', body: '認証コードをクリップボードにコピーしました（コード非表示）' }
    ]);
    // どの通知にも実際の OTP 文字列が含まれないこと
    expect(osNotifs.some((n) => n.body.includes('991122') || n.title.includes('991122'))).toBe(false);

    // 4. 通知削除
    expect(mirror.handleRemoved({ type: 'notification_removed', key: 'k2' })).toBe(true);
    expect(mirror.getNotifications().map((n) => n.key)).toEqual(['k3', 'k1']);
  });

  it('lowBatteryMonitor: 非充電時20%以下で1回通知し、25%以上または充電開始でリセットされる', () => {
    let settings = createDefaultSettings({ lowBatteryNotifyEnabled: true });
    const osNotifs: Array<{ title: string; body: string }> = [];
    const monitor = new LowBatteryMonitor({
      getSettings: () => settings,
      notify: (title, body) => osNotifs.push({ title, body })
    });

    // 30% 非充電 -> 通知なし
    expect(monitor.update({ type: 'device_status', batteryLevel: 30, isCharging: false, ts: 1 }).notified).toBe(false);
    expect(osNotifs).toHaveLength(0);

    // 20% 非充電 -> 初回通知
    expect(monitor.update({ type: 'device_status', batteryLevel: 20, isCharging: false, ts: 2 }).notified).toBe(true);
    expect(osNotifs).toHaveLength(1);

    // 18% 非充電 -> 連続では通知しない
    expect(monitor.update({ type: 'device_status', batteryLevel: 18, isCharging: false, ts: 3 }).notified).toBe(false);
    expect(osNotifs).toHaveLength(1);

    // 充電開始 (18% 充電中) -> リセット
    expect(monitor.update({ type: 'device_status', batteryLevel: 18, isCharging: true, ts: 4 }).notified).toBe(false);
    expect(monitor.isNotifiedLow()).toBe(false);

    // 充電解除 19% -> 再通知
    expect(monitor.update({ type: 'device_status', batteryLevel: 19, isCharging: false, ts: 5 }).notified).toBe(true);
    expect(osNotifs).toHaveLength(2);

    // 25% 以上へ回復 -> リセット
    expect(monitor.update({ type: 'device_status', batteryLevel: 25, isCharging: false, ts: 6 }).notified).toBe(false);
    expect(monitor.isNotifiedLow()).toBe(false);

    // 設定 OFF 時は通知しない
    settings = createDefaultSettings({ lowBatteryNotifyEnabled: false });
    expect(monitor.update({ type: 'device_status', batteryLevel: 15, isCharging: false, ts: 7 }).notified).toBe(false);
    expect(osNotifs).toHaveLength(2);

    expect(formatTrayTooltip('Xperia 1 VI', { batteryLevel: 15, isCharging: false, updatedAt: 7 })).toBe(
      'LinkFlow - Xperia 1 VI (電池: 15%)'
    );
    expect(formatTrayTooltip('Xperia 1 VI', { batteryLevel: 85, isCharging: true, updatedAt: 8 })).toBe(
      'LinkFlow - Xperia 1 VI (電池: 85% 充電中)'
    );
  });

  it('remoteControl: 権限設定により電源操作を拒否でき、DI ランナーで安全にコマンド実行できる', async () => {
    let settings = createDefaultSettings({ allowRemotePowerControl: false });
    const executed: RemoteInputCommand[] = [];
    let shutdownCalled = false;

    const fakeRunner: RemoteInputRunner = {
      execute: async (cmd) => {
        executed.push(cmd);
      },
      shutdown: async () => {
        shutdownCalled = true;
      }
    };

    const remote = new RemoteControlManager({
      getSettings: () => settings,
      runner: fakeRunner
    });

    await remote.execute({ action: 'text_input', text: 'テスト入力' });
    expect(executed).toEqual([{ action: 'text_input', text: 'テスト入力' }]);

    await expect(remote.execute({ action: 'power', command: 'lock' })).rejects.toBeInstanceOf(
      RemotePowerControlDisabledError
    );
    await expect(remote.execute({ action: 'invalid_action' })).rejects.toBeInstanceOf(
      InvalidRemoteInputError
    );

    settings = createDefaultSettings({ allowRemotePowerControl: true });
    await remote.execute({ action: 'power', command: 'lock' });
    expect(executed).toHaveLength(2);

    await remote.shutdown();
    expect(shutdownCalled).toBe(true);

    const psScript = buildPowerShellWorkerScript();
    expect(psScript).toContain('SendInput');
    expect(psScript).toContain('GetCursorPos');
    expect(psScript).toContain('SetCursorPos');
    expect(psScript).toContain('LockWorkStation');
    expect(psScript).toContain('SetSuspendState');
    expect(psScript).toContain('KEYEVENTF_UNICODE');

    expect(encodeWorkerCommand(1, { action: 'mouse_move', dx: 10, dy: -5 })).toBe('1\tmouse_move\t10\t-5');
    expect(encodeWorkerCommand(2, { action: 'mouse_button', button: 'left', down: true })).toBe(
      '2\tmouse_button\tleft\t1'
    );
    const expectedB64 = Buffer.from('こんにちは', 'utf8').toString('base64');
    expect(encodeWorkerCommand(3, { action: 'text_input', text: 'こんにちは' })).toBe(
      `3\ttext_input\t${expectedB64}`
    );
  });

  it('PowerShellRemoteInputRunner: READY待ち・mouse_moveコアレッシング・seq照合・shutdown が動作する', async () => {
    const receivedLines: string[] = [];
    const runner = new PowerShellRemoteInputRunner({
      platform: 'win32',
      startupTimeoutMs: 2000,
      commandTimeoutMs: 2000,
      spawnRunner: () => {
        const stdout = new PassThrough();
        const stderr = new PassThrough();
        const exitListeners: Array<(code: number | null, signal: NodeJS.Signals | null) => void> = [];
        let buffer = '';

        const proc: RemoteWorkerProcessLike = {
          killed: false,
          stdout,
          stderr,
          stdin: {
            writable: true,
            write(chunk: string) {
              buffer += chunk;
              let idx = buffer.indexOf('\n');
              while (idx >= 0) {
                const line = buffer.slice(0, idx).trim();
                buffer = buffer.slice(idx + 1);
                if (line) {
                  receivedLines.push(line);
                  const seq = line.split('\t')[0];
                  const action = line.split('\t')[1];
                  setTimeout(() => {
                    stdout.write(`OK\t${seq}\n`);
                    if (action === '__exit__') {
                      proc.killed = true;
                      stdout.end();
                      for (const fn of exitListeners) fn(0, null);
                    }
                  }, 10);
                }
                idx = buffer.indexOf('\n');
              }
              return true;
            },
            end() {
              // ignore
            }
          },
          kill() {
            proc.killed = true;
            for (const fn of exitListeners) fn(0, null);
            return true;
          },
          on(event, listener) {
            if (event === 'exit') {
              exitListeners.push(listener as (code: number | null, signal: NodeJS.Signals | null) => void);
            }
            return proc;
          },
          once(event, listener) {
            if (event === 'exit') {
              exitListeners.push(listener as (code: number | null, signal: NodeJS.Signals | null) => void);
            }
            return proc;
          }
        };

        setTimeout(() => {
          stdout.write('READY\n');
        }, 15);

        return proc;
      }
    });

    await runner.warmup();

    // 1つ目を即送出し、処理待ちの間に2・3・4番目を積んでコアレッシングされるか確認
    const p1 = runner.execute({ action: 'key_press', key: 'enter' });
    const p2 = runner.execute({ action: 'mouse_move', dx: 5, dy: 10 });
    const p3 = runner.execute({ action: 'mouse_move', dx: -2, dy: 4 });
    const p4 = runner.execute({ action: 'mouse_button', button: 'left', down: true });

    await Promise.all([p1, p2, p3, p4]);
    await runner.shutdown();

    expect(receivedLines[0]).toBe('1\tkey_press\tenter');
    expect(receivedLines[1]).toBe('2\tmouse_move\t3\t14');
    expect(receivedLines[2]).toBe('3\tmouse_button\tleft\t1');
    expect(receivedLines[3]).toBe('4\t__exit__');
  });

  it('server & client: POST /api/clipboard, POST /api/remote-input, WS Phase 2 双方向疎通', async () => {
    const tempRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'linkflow-p2-'));
    const security = new SecurityManager({
      storageDir: path.join(tempRoot, 'store'),
      pcName: 'TEST-PC-P2',
      safeStorageOverride: null
    });
    const transfer = new TransferManager(() => security.getSettings(), {
      copyImageToClipboard: () => false,
      showNotification: () => {}
    });

    const receivedTexts: Array<{ text: string; hash: string; origin: string }> = [];
    const receivedImages: Array<{ pngBuffer: Buffer; hash: string; origin: string }> = [];
    const receivedRemote: RemoteInputCommand[] = [];
    const receivedNotifs: string[] = [];
    const receivedStatuses: number[] = [];

    const server = new LinkFlowServer({
      port: 0,
      host: '127.0.0.1',
      security,
      transfer,
      callbacks: {
        onClipboardText: (msg) => {
          receivedTexts.push({ text: msg.text, hash: msg.hash, origin: msg.origin });
        },
        onClipboardImage: (msg) => {
          receivedImages.push({ pngBuffer: msg.pngBuffer, hash: msg.hash, origin: msg.origin });
        },
        onRemoteInput: (cmd) => {
          receivedRemote.push(cmd);
        },
        onNotificationPosted: (msg) => {
          receivedNotifs.push(msg.key);
        },
        onDeviceStatus: (msg) => {
          receivedStatuses.push(msg.batteryLevel);
        }
      }
    });

    cleanups.push(async () => {
      await server.stop();
      fs.rmSync(tempRoot, { recursive: true, force: true });
    });

    const port = await server.start();
    const identity = security.getOrCreateIdentity();

    // ペアリングして authToken 取得
    const issued = security.issuePairToken();
    const androidCert = generateSelfSignedCert('android-p2');
    const pairBody = Buffer.from(
      JSON.stringify({
        pairToken: issued.token,
        deviceId: 'android-p2',
        deviceName: 'Xperia 1 VI',
        androidPort: 51821,
        androidCertFingerprint: androidCert.certFingerprint
      })
    );
    const pairRes = await pinnedHttpsRequest(
      port,
      identity.certFingerprint,
      'POST',
      '/api/pair',
      { 'Content-Type': 'application/json', 'Content-Length': String(pairBody.length) },
      pairBody
    );
    const { authToken } = JSON.parse(pairRes.body) as { authToken: string };

    // 1. POST /api/clipboard (未認証は 401)
    const unauthClip = await pinnedHttpsRequest(
      port,
      identity.certFingerprint,
      'POST',
      '/api/clipboard',
      { 'Content-Type': 'application/json' },
      Buffer.from(JSON.stringify({ kind: 'text', text: 'x', hash: hashClipboardText('x'), origin: 'android' }))
    );
    expect(unauthClip.statusCode).toBe(401);

    // 2. POST /api/clipboard (JSON テキスト)
    const clipText = 'スマホからのテキスト送信';
    const clipTextHash = hashClipboardText(clipText);
    const clipTextRes = await pinnedHttpsRequest(
      port,
      identity.certFingerprint,
      'POST',
      '/api/clipboard',
      {
        Authorization: `Bearer ${authToken}`,
        'Content-Type': 'application/json'
      },
      Buffer.from(JSON.stringify({ kind: 'text', text: clipText, hash: clipTextHash, origin: 'android' }))
    );
    expect(clipTextRes.statusCode).toBe(200);
    expect(JSON.parse(clipTextRes.body)).toEqual({ ok: true, hash: clipTextHash });
    expect(receivedTexts).toEqual([{ text: clipText, hash: clipTextHash, origin: 'android' }]);

    // 3. POST /api/clipboard (PNG バイナリ・X-Clipboard-Hash 省略時はサーバ側算出)
    const pngBytes = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0x00]);
    const expectedPngHash = hashClipboardBuffer(pngBytes);
    const clipImgRes = await pinnedHttpsRequest(
      port,
      identity.certFingerprint,
      'POST',
      '/api/clipboard',
      {
        Authorization: `Bearer ${authToken}`,
        'Content-Type': 'image/png',
        'X-Clipboard-Origin': 'android',
        'Content-Length': String(pngBytes.length)
      },
      pngBytes
    );
    expect(clipImgRes.statusCode).toBe(200);
    expect(JSON.parse(clipImgRes.body)).toEqual({ ok: true, hash: expectedPngHash });
    expect(receivedImages).toHaveLength(1);
    expect(receivedImages[0].pngBuffer).toEqual(pngBytes);

    // 4. POST /api/remote-input (400, 403, 200)
    const badRemote = await pinnedHttpsRequest(
      port,
      identity.certFingerprint,
      'POST',
      '/api/remote-input',
      {
        Authorization: `Bearer ${authToken}`,
        'Content-Type': 'application/json'
      },
      Buffer.from(JSON.stringify({ action: 'unknown' }))
    );
    expect(badRemote.statusCode).toBe(400);

    security.updateSettings({ allowRemotePowerControl: false });
    const forbiddenPower = await pinnedHttpsRequest(
      port,
      identity.certFingerprint,
      'POST',
      '/api/remote-input',
      {
        Authorization: `Bearer ${authToken}`,
        'Content-Type': 'application/json'
      },
      Buffer.from(JSON.stringify({ action: 'power', command: 'lock' }))
    );
    expect(forbiddenPower.statusCode).toBe(403);

    const okRemote = await pinnedHttpsRequest(
      port,
      identity.certFingerprint,
      'POST',
      '/api/remote-input',
      {
        Authorization: `Bearer ${authToken}`,
        'Content-Type': 'application/json'
      },
      Buffer.from(JSON.stringify({ action: 'mouse_move', dx: 15, dy: -10 }))
    );
    expect(okRemote.statusCode).toBe(200);
    expect(receivedRemote).toEqual([{ action: 'mouse_move', dx: 15, dy: -10 }]);

    // 5. WebSocket Phase 2 イベント送受信
    const wsReceivedFromPc: unknown[] = [];
    await new Promise<void>((resolve, reject) => {
      const ws = new WebSocket(`wss://127.0.0.1:${port}/ws`, {
        rejectUnauthorized: false,
        headers: { Authorization: `Bearer ${authToken}` }
      });
      ws.on('error', reject);
      ws.on('open', () => {
        ws.send(
          JSON.stringify({
            type: 'notification_posted',
            key: 'notif-1',
            packageName: 'com.example',
            appName: 'Example',
            title: 'T',
            text: 'Hello',
            otpCode: null,
            canReply: true,
            postedAt: 100
          })
        );
        ws.send(JSON.stringify({ type: 'device_status', batteryLevel: 64, isCharging: true, ts: 200 }));

        setTimeout(() => {
          server.sendWsClipboardText('PCからWS送信');
          server.sendWsNotificationReply('notif-1', '了解');
          server.sendWsFindPhone('start');
        }, 50);
      });
      ws.on('message', (data) => {
        wsReceivedFromPc.push(JSON.parse(data.toString('utf8')));
        if (wsReceivedFromPc.length >= 3) {
          ws.close();
          resolve();
        }
      });
    });

    expect(receivedNotifs).toEqual(['notif-1']);
    expect(receivedStatuses).toEqual([64]);
    expect(wsReceivedFromPc).toHaveLength(3);
    expect(wsReceivedFromPc.map((m) => (m as { type: string }).type)).toEqual([
      'clipboard_sync',
      'notification_reply',
      'find_phone'
    ]);

    // 6. AndroidHttpsClient Phase 2 メソッド検証
    const mockAndroidCert = generateSelfSignedCert('mock-android-p2');
    const mockRequests: Array<{ url: string; contentType?: string; bodyLen: number }> = [];
    const mockAndroid = https.createServer(
      { cert: mockAndroidCert.certPem, key: mockAndroidCert.keyPem },
      (req, res) => {
        const chunks: Buffer[] = [];
        req.on('data', (c: Buffer) => chunks.push(c));
        req.on('end', () => {
          const body = Buffer.concat(chunks);
          mockRequests.push({
            url: req.url ?? '',
            contentType: req.headers['content-type'],
            bodyLen: body.length
          });
          if (req.url === '/api/clipboard') {
            res.writeHead(200, { 'Content-Type': 'application/json' });
            res.end(JSON.stringify({ ok: true, hash: hashClipboardBuffer(body) }));
            return;
          }
          if (req.url === '/api/notifications/reply') {
            res.writeHead(200, { 'Content-Type': 'application/json' });
            res.end(JSON.stringify({ ok: true }));
            return;
          }
          if (req.url === '/api/find-phone') {
            const parsed = JSON.parse(body.toString('utf8')) as { action: string };
            res.writeHead(200, { 'Content-Type': 'application/json' });
            res.end(JSON.stringify({ ok: true, active: parsed.action === 'start' }));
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
      expectedCertFingerprint: mockAndroidCert.certFingerprint,
      authToken
    });

    const pushTxt = await client.pushClipboardText('127.0.0.1', androidPort, 'hello android');
    expect(pushTxt.ok).toBe(true);

    const pngOut = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x11, 0x22]);
    const pushImg = await client.pushClipboardImage('127.0.0.1', androidPort, pngOut);
    expect(pushImg.ok).toBe(true);
    expect(pushImg.hash).toBe(hashClipboardBuffer(pngOut));

    const replyRes = await client.replyNotification('127.0.0.1', androidPort, 'k1', '了解！');
    expect(replyRes.ok).toBe(true);

    const findRes = await client.findPhone('127.0.0.1', androidPort, 'start');
    expect(findRes).toEqual({ ok: true, active: true });

    expect(mockRequests.some((r) => r.url === '/api/clipboard' && r.contentType === 'image/png')).toBe(true);
    expect(CLIPBOARD_IMAGE_MAX_BYTES).toBe(8 * 1024 * 1024);
  });
});
