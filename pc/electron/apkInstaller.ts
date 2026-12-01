import { execFile } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import type { AndroidHttpsClient } from './client';
import type { UploadResponse } from './protocol';

export interface ApkTransferResult {
  method: 'adb' | 'wifi';
  detail: string;
  uploadResponse?: UploadResponse;
}

/**
 * `adb devices` の出力からオンライン端末（status === 'device'）のシリアル一覧を抽出する。
 */
export function parseAdbDevicesOutput(stdout: string): string[] {
  const devices: string[] = [];
  const lines = stdout.split(/\r?\n/);
  for (const line of lines) {
    const trimmed = line.trim();
    if (!trimmed || trimmed.startsWith('List of devices')) continue;
    const parts = trimmed.split(/\s+/);
    if (parts.length >= 2 && parts[1] === 'device') {
      devices.push(parts[0]);
    }
  }
  return devices;
}

function runExecFile(
  command: string,
  args: string[],
  timeoutMs = 60000
): Promise<{ stdout: string; stderr: string }> {
  return new Promise((resolve, reject) => {
    execFile(command, args, { timeout: timeoutMs, windowsHide: true }, (err, stdout, stderr) => {
      if (err) {
        reject(new Error(`${err.message}${stderr ? `: ${stderr}` : ''}`));
        return;
      }
      resolve({ stdout: stdout ?? '', stderr: stderr ?? '' });
    });
  });
}

/**
 * ADB 接続中の Android 端末があるか確認し、1台以上あれば最初のシリアルを返す。
 */
export async function findConnectedAdbDevice(
  execRunner: typeof runExecFile = runExecFile
): Promise<string | null> {
  try {
    const { stdout } = await execRunner('adb', ['devices'], 5000);
    const devices = parseAdbDevicesOutput(stdout);
    return devices[0] ?? null;
  } catch {
    return null;
  }
}

export interface SendApkOptions {
  apkPath: string;
  adbSilentInstall: boolean;
  targetHost: string | null;
  targetPort: number;
  client: AndroidHttpsClient | null;
  execRunner?: typeof runExecFile;
}

/**
 * APK 送信を実行する。
 * ADB サイレント導入が ON かつ ADB 端末接続中であれば `adb install -r` を実行し、
 * それ以外は Android `/api/upload` (X-Transfer-Kind: apk) へワイヤレス転送する。
 */
export async function sendApk(options: SendApkOptions): Promise<ApkTransferResult> {
  if (!fs.existsSync(options.apkPath)) {
    throw new Error(`APK ファイルが見つかりません: ${options.apkPath}`);
  }

  const execRunner = options.execRunner ?? runExecFile;

  if (options.adbSilentInstall) {
    const serial = await findConnectedAdbDevice(execRunner);
    if (serial) {
      const { stdout } = await execRunner('adb', ['-s', serial, 'install', '-r', options.apkPath], 120000);
      return {
        method: 'adb',
        detail: `ADB (${serial}) でサイレントインストールしました: ${stdout.trim() || 'Success'}`
      };
    }
  }

  if (!options.client || !options.targetHost) {
    throw new Error('ペアリング済み端末への接続先が利用できないため APK を送信できません。');
  }

  const fileName = path.basename(options.apkPath);
  const uploadResponse = await options.client.uploadFile(options.targetHost, options.targetPort, {
    filePath: options.apkPath,
    fileName,
    mimeType: 'application/vnd.android.package-archive',
    kind: 'apk'
  });

  return {
    method: 'wifi',
    detail: `スマホへ APK をワイヤレス送信しました (${uploadResponse.savedPath})`,
    uploadResponse
  };
}
