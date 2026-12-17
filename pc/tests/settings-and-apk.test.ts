import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { parseAdbDevicesOutput, sendApk } from '../electron/apkInstaller';
import type { AndroidHttpsClient } from '../electron/client';
import {
  DEFAULT_RELAY_URL,
  LEGACY_RELAY_URL_SHA256,
  SecurityManager,
  isLegacyRelayUrl
} from '../electron/security';

describe('settings & apkInstaller: 設定永続化と APK 導入分岐テスト', () => {
  const tempDirs: string[] = [];

  afterEach(() => {
    while (tempDirs.length > 0) {
      fs.rmSync(tempDirs.pop()!, { recursive: true, force: true });
    }
  });

  it('全設定項目の既定値と変更・永続化が正しく動作する', () => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'linkflow-settings-'));
    tempDirs.push(dir);

    const manager1 = new SecurityManager({
      storageDir: dir,
      safeStorageOverride: null
    });

    const defaults = manager1.getSettings();
    expect(defaults.autoCopyReceivedImages).toBe(true);
    expect(defaults.edgeDropEnabled).toBe(true);
    expect(defaults.edgeDropSide).toBe('right');
    expect(defaults.edgeDropVerticalPos).toBe(100);
    expect(defaults.edgeDropHeight).toBe(180);
    expect(defaults.hotkeyEnabled).toBe(true);
    expect(defaults.hotkey).toBe('CommandOrControl+Shift+S');
    expect(defaults.meteredSyncMode).toBe('thumbnail_only');
    expect(defaults.openAtLogin).toBe(true);
    expect(defaults.adbSilentInstall).toBe(false);
    expect(defaults.relayEnabled).toBe(true);
    expect(defaults.relayUrl).toBe(DEFAULT_RELAY_URL);
    expect(defaults.clipboardSyncEnabled).toBe(true);
    expect(defaults.notificationMirrorEnabled).toBe(true);
    expect(defaults.privacyMode).toBe(false);
    expect(defaults.autoCopyOtp).toBe(true);
    expect(defaults.lowBatteryNotifyEnabled).toBe(true);
    expect(defaults.allowRemotePowerControl).toBe(true);

    manager1.updateSettings({
      autoCopyReceivedImages: false,
      edgeDropEnabled: false,
      edgeDropSide: 'left',
      edgeDropVerticalPos: 85,
      edgeDropHeight: 260,
      hotkeyEnabled: false,
      hotkey: 'CommandOrControl+Alt+S',
      meteredSyncMode: 'manual_only',
      openAtLogin: false,
      adbSilentInstall: true,
      relayEnabled: false,
      relayUrl: 'https://relay.example.com',
      clipboardSyncEnabled: false,
      notificationMirrorEnabled: false,
      privacyMode: true,
      autoCopyOtp: false,
      lowBatteryNotifyEnabled: false,
      allowRemotePowerControl: false
    });

    const manager2 = new SecurityManager({
      storageDir: dir,
      safeStorageOverride: null
    });
    const reloaded = manager2.getSettings();
    expect(reloaded.autoCopyReceivedImages).toBe(false);
    expect(reloaded.edgeDropEnabled).toBe(false);
    expect(reloaded.edgeDropSide).toBe('left');
    expect(reloaded.edgeDropVerticalPos).toBe(85);
    expect(reloaded.edgeDropHeight).toBe(260);

    // 範囲外の値は安全にクランプされること
    const clamped = manager2.updateSettings({
      edgeDropVerticalPos: 150,
      edgeDropHeight: 30
    });
    expect(clamped.edgeDropVerticalPos).toBe(100);
    expect(clamped.edgeDropHeight).toBe(80);
    expect(reloaded.hotkeyEnabled).toBe(false);
    expect(reloaded.hotkey).toBe('CommandOrControl+Alt+S');
    expect(reloaded.meteredSyncMode).toBe('manual_only');
    expect(reloaded.openAtLogin).toBe(false);
    expect(reloaded.adbSilentInstall).toBe(true);
    expect(reloaded.relayEnabled).toBe(false);
    expect(reloaded.relayUrl).toBe('https://relay.example.com');
    expect(reloaded.clipboardSyncEnabled).toBe(false);
    expect(reloaded.notificationMirrorEnabled).toBe(false);
    expect(reloaded.privacyMode).toBe(true);
    expect(reloaded.autoCopyOtp).toBe(false);
    expect(reloaded.lowBatteryNotifyEnabled).toBe(false);
    expect(reloaded.allowRemotePowerControl).toBe(false);

    // 旧 settings.json / paired.dat に manualTailscaleIp / tailscaleIp が残っていても安全に読み込めること
    const legacyDir = fs.mkdtempSync(path.join(os.tmpdir(), 'linkflow-legacy-'));
    tempDirs.push(legacyDir);
    fs.writeFileSync(
      path.join(legacyDir, 'settings.json'),
      JSON.stringify({ manualTailscaleIp: '100.64.0.99', openAtLogin: false }),
      'utf8'
    );
    fs.writeFileSync(
      path.join(legacyDir, 'paired.dat'),
      JSON.stringify({
        encrypted: false,
        payload: {
          deviceId: 'old-1',
          deviceName: 'Old Phone',
          androidPort: 51821,
          androidCertFingerprint: 'a'.repeat(64),
          tailscaleIp: '100.64.0.88',
          lastLanIp: '192.168.1.50',
          authToken: 'b'.repeat(64),
          pairedAt: 1000
        }
      }),
      'utf8'
    );
    const legacyManager = new SecurityManager({ storageDir: legacyDir, safeStorageOverride: null });
    const legacySettings = legacyManager.getSettings();
    expect(legacySettings.openAtLogin).toBe(false);
    expect(legacySettings.relayEnabled).toBe(true);
    expect(legacySettings.relayUrl).toBe(DEFAULT_RELAY_URL);
    expect((legacySettings as unknown as Record<string, unknown>).manualTailscaleIp).toBeUndefined();
    const legacyPaired = legacyManager.getPairedDevice();
    expect(legacyPaired?.deviceId).toBe('old-1');
    expect(legacyPaired?.lastLanIp).toBe('192.168.1.50');
  });

  it('isLegacyRelayUrl は旧既定のハッシュ一覧にあれば true（末尾 / 付きでも true）、なければ false', () => {
    const hashes = ['1f5de126b7a88d9379ca970e2ff26148ae9366dd7a1588bf9bcab6c5a37ec079'];
    expect(isLegacyRelayUrl('https://relay.example.com', hashes)).toBe(true);
    expect(isLegacyRelayUrl('https://relay.example.com/', hashes)).toBe(true);
    expect(isLegacyRelayUrl(' https://relay.example.com/ ', hashes)).toBe(true);
    expect(isLegacyRelayUrl('https://other.example.com', hashes)).toBe(false);
    expect(isLegacyRelayUrl('https://relay.example.com', [])).toBe(false);
    // 既定 URL は旧扱いにならない
    expect(isLegacyRelayUrl(DEFAULT_RELAY_URL)).toBe(false);
    expect(LEGACY_RELAY_URL_SHA256.length).toBeGreaterThan(0);
  });

  it('settings.json の自前の中継 URL はそのまま残る', () => {
    const customDir = fs.mkdtempSync(path.join(os.tmpdir(), 'linkflow-customrelay-'));
    tempDirs.push(customDir);
    fs.writeFileSync(
      path.join(customDir, 'settings.json'),
      JSON.stringify({ relayUrl: 'https://relay.example.com' }),
      'utf8'
    );
    const customManager = new SecurityManager({ storageDir: customDir, safeStorageOverride: null });
    expect(customManager.getSettings().relayUrl).toBe('https://relay.example.com');
  });

  it('onboardingShown の既定は false で、更新後は作り直した SecurityManager でも true になる', () => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'linkflow-onboarding-'));
    tempDirs.push(dir);
    const manager1 = new SecurityManager({ storageDir: dir, safeStorageOverride: null });
    expect(manager1.getSettings().onboardingShown).toBe(false);
    manager1.updateSettings({ onboardingShown: true });
    expect(manager1.getSettings().onboardingShown).toBe(true);
    const manager2 = new SecurityManager({ storageDir: dir, safeStorageOverride: null });
    expect(manager2.getSettings().onboardingShown).toBe(true);
  });

  it('onboardingShown が無い古い settings.json を読んでも false が入る', () => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'linkflow-onboarding-old-'));
    tempDirs.push(dir);
    fs.writeFileSync(path.join(dir, 'settings.json'), JSON.stringify({ openAtLogin: false }), 'utf8');
    const manager = new SecurityManager({ storageDir: dir, safeStorageOverride: null });
    expect(manager.getSettings().onboardingShown).toBe(false);
    expect(manager.getSettings().openAtLogin).toBe(false);
  });

  it('adb devices 出力からオンライン端末のみを抽出する', () => {
    const out = `
List of devices attached
emulator-5554\toffline
RF8M12345AB\tdevice
192.168.1.30:5555\tunauthorized
`;
    expect(parseAdbDevicesOutput(out)).toEqual(['RF8M12345AB']);
  });

  it('ADB サイレント導入 ON かつ端末接続時は adb install -r を実行し、OFF 時は /api/upload へフォールバックする', async () => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'linkflow-apk-'));
    tempDirs.push(dir);
    const apkPath = path.join(dir, 'app-release.apk');
    fs.writeFileSync(apkPath, Buffer.from('PK-dummy-apk'));

    const uploadMock = vi.fn().mockResolvedValue({
      ok: true,
      transferId: 'tx-apk-1',
      savedPath: '/storage/emulated/0/Download/app-release.apk'
    });
    const fakeClient = { uploadFile: uploadMock } as unknown as AndroidHttpsClient;

    const adbCommands: string[][] = [];
    const fakeExec = async (_cmd: string, args: string[]) => {
      adbCommands.push(args);
      if (args[0] === 'devices') {
        return { stdout: 'List of devices attached\nSERIAL123\tdevice\n', stderr: '' };
      }
      return { stdout: 'Success\n', stderr: '' };
    };

    // 1. ADB ON & 端末あり -> adb install -r
    const adbResult = await sendApk({
      apkPath,
      adbSilentInstall: true,
      targetHost: '192.168.1.20',
      targetPort: 51821,
      client: fakeClient,
      execRunner: fakeExec
    });
    expect(adbResult.method).toBe('adb');
    expect(adbCommands).toEqual([['devices'], ['-s', 'SERIAL123', 'install', '-r', apkPath]]);
    expect(uploadMock).not.toHaveBeenCalled();

    // 2. ADB OFF -> ワイヤレス転送 (X-Transfer-Kind: apk)
    const wifiResult = await sendApk({
      apkPath,
      adbSilentInstall: false,
      targetHost: '192.168.1.20',
      targetPort: 51821,
      client: fakeClient,
      execRunner: fakeExec
    });
    expect(wifiResult.method).toBe('wifi');
    expect(uploadMock).toHaveBeenCalledWith('192.168.1.20', 51821, {
      filePath: apkPath,
      fileName: 'app-release.apk',
      mimeType: 'application/vnd.android.package-archive',
      kind: 'apk'
    });
  });
});
