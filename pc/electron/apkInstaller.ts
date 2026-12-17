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

/**
 * adb devices の一覧からエミュレーター（emulator-5554 など）を除く。
 * 実機が無くても開発用のエミュレーターが先頭に出て、誤ってそれを選んでしまうのを防ぐ。
 */
export function filterPhysicalAdbDevices(serials: readonly string[]): string[] {
  return serials.filter((serial) => !/^emulator-/i.test(serial.trim()));
}

/** ADB の端末選びに使う、LinkFlow の端末側の手がかり */
export interface AdbSerialHints {
  /** 端末に紐づけた ADB シリアル */
  adbSerial?: string | null;
  /** 直近の LAN IP（ワイヤレス ADB は「IP:ポート」がシリアルになる） */
  lastLanIp?: string | null;
}

/**
 * 実機の ADB シリアルを選ぶ。優先順: 端末の adbSerial → lastLanIp:* → 残りの実機の先頭。
 * emulator-* は常に除外する。
 */
export function pickPreferredAdbSerial(
  serials: readonly string[],
  hints: AdbSerialHints = {}
): string | null {
  const physical = filterPhysicalAdbDevices(serials);
  if (physical.length === 0) return null;
  if (hints.adbSerial && physical.includes(hints.adbSerial)) {
    return hints.adbSerial;
  }
  if (hints.lastLanIp) {
    const prefix = `${hints.lastLanIp}:`;
    const byIp = physical.find((serial) => serial.startsWith(prefix));
    if (byIp) return byIp;
  }
  return physical[0] ?? null;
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
 * ADB 接続中の Android 実機があるか確認し、1台以上あれば（エミュレーターを除いて）選んだシリアルを返す。
 */
export async function findConnectedAdbDevice(
  execRunner: typeof runExecFile = runExecFile,
  hints: AdbSerialHints = {}
): Promise<string | null> {
  try {
    const { stdout } = await execRunner('adb', ['devices'], 5000);
    return pickPreferredAdbSerial(parseAdbDevicesOutput(stdout), hints);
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
  /** アクティブ端末の ADB の手がかり（複数の実機があるときの選択用） */
  adbHints?: AdbSerialHints;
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
    const serial = await findConnectedAdbDevice(execRunner, options.adbHints);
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
