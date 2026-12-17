import { execFile, spawn } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import {
  filterPhysicalAdbDevices,
  parseAdbDevicesOutput,
  pickPreferredAdbSerial,
  type AdbSerialHints
} from './apkInstaller';
import type { AppSettings, ScrcpyStatus } from './types';

export { filterPhysicalAdbDevices, pickPreferredAdbSerial, type AdbSerialHints };

export interface ScrcpyChildProcessLike {
  killed?: boolean;
  kill(signal?: NodeJS.Signals | number): boolean;
  on(event: 'exit', listener: (code: number | null, signal: NodeJS.Signals | null) => void): this;
  on(event: 'error', listener: (err: Error) => void): this;
  stderr?: {
    on(event: 'data', listener: (chunk: Buffer | string) => void): unknown;
  } | null;
}

export type ExecRunner = (
  command: string,
  args: string[],
  timeoutMs?: number
) => Promise<{ stdout: string; stderr: string }>;

export type SpawnRunner = (command: string, args: string[]) => ScrcpyChildProcessLike;

export interface ScrcpyManagerOptions {
  getSettings: () => AppSettings;
  projectRootDir?: string;
  fileExists?: (filePath: string) => boolean;
  execRunner?: ExecRunner;
  spawnRunner?: SpawnRunner;
  platform?: NodeJS.Platform;
  onStatusChanged?: (status: ScrcpyStatus) => void;
}

function defaultFileExists(filePath: string): boolean {
  try {
    return fs.existsSync(filePath) && fs.statSync(filePath).isFile();
  } catch {
    return false;
  }
}

function defaultExecRunner(
  command: string,
  args: string[],
  timeoutMs = 5000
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

function defaultSpawnRunner(command: string, args: string[]): ScrcpyChildProcessLike {
  return spawn(command, args, {
    windowsHide: false,
    stdio: ['ignore', 'ignore', 'pipe']
  });
}

/**
 * scrcpy.exe の探索・ADB 接続検出・高画質ミラーリングプロセスの起動/終了を管理する。
 */
const SCRCPY_MISSING_CACHE_TTL_MS = 60_000;

export class ScrcpyManager {
  private readonly getSettings: () => AppSettings;
  private readonly projectRootDir: string;
  private readonly fileExists: (filePath: string) => boolean;
  private readonly execRunner: ExecRunner;
  private readonly spawnRunner: SpawnRunner;
  private readonly platform: NodeJS.Platform;
  private readonly onStatusChanged?: (status: ScrcpyStatus) => void;

  /** アクティブ端末の手がかり（ADB の端末選びに使う） */
  private adbHints: AdbSerialHints = {};
  private child: ScrcpyChildProcessLike | null = null;
  private lastError: string | null = null;
  private cachedExecutablePath: string | null | undefined = undefined;
  private cachedExecutableSetting: string | undefined = undefined;
  private cachedExecutableCheckedAt = 0;
  private cachedStatus: ScrcpyStatus = {
    installed: false,
    executablePath: null,
    running: false,
    cursorRunning: false,
    adbAvailable: false,
    adbDevices: [],
    guideMessage:
      'scrcpy の状態を確認してください（β版機能の画面ミラー・シームレスカーソルに利用します）。',
    lastError: null
  };

  constructor(options: ScrcpyManagerOptions) {
    this.getSettings = options.getSettings;
    this.projectRootDir = options.projectRootDir ?? path.resolve(__dirname, '..');
    this.fileExists = options.fileExists ?? defaultFileExists;
    this.execRunner = options.execRunner ?? defaultExecRunner;
    this.spawnRunner = options.spawnRunner ?? defaultSpawnRunner;
    this.platform = options.platform ?? process.platform;
    this.onStatusChanged = options.onStatusChanged;
  }

  /** アクティブ端末が切り替わったときに、ADB の端末選びの手がかりを更新する */
  setAdbHints(hints: AdbSerialHints): void {
    this.adbHints = { ...hints };
  }

  getCachedStatus(): ScrcpyStatus {
    return {
      ...this.cachedStatus,
      adbDevices: [...this.cachedStatus.adbDevices]
    };
  }

  clearExecutableCache(): void {
    this.cachedExecutablePath = undefined;
    this.cachedExecutableSetting = undefined;
    this.cachedExecutableCheckedAt = 0;
  }

  private cacheExecutableResult(configured: string, resolved: string | null): string | null {
    this.cachedExecutableSetting = configured;
    this.cachedExecutablePath = resolved;
    this.cachedExecutableCheckedAt = Date.now();
    return resolved;
  }

  /**
   * 設定パス → pc/bin/scrcpy/scrcpy.exe → PATH の順に scrcpy 実行ファイルを探索する。
   * 未検出結果は 60 秒キャッシュし、検出済みパスは設定変更や実体消失までキャッシュして where 連打を防ぐ。
   */
  async resolveExecutablePath(): Promise<string | null> {
    const exeName = this.platform === 'win32' ? 'scrcpy.exe' : 'scrcpy';
    const configured = this.getSettings().scrcpyPath?.trim() ?? '';

    if (this.cachedExecutableSetting === configured && this.cachedExecutablePath !== undefined) {
      if (this.cachedExecutablePath !== null) {
        if (this.fileExists(this.cachedExecutablePath)) {
          return this.cachedExecutablePath;
        }
      } else if (Date.now() - this.cachedExecutableCheckedAt < SCRCPY_MISSING_CACHE_TTL_MS) {
        return null;
      }
    }

    if (configured) {
      if (this.fileExists(configured)) {
        return this.cacheExecutableResult(configured, configured);
      }
      const inConfiguredDir = path.join(configured, exeName);
      if (this.fileExists(inConfiguredDir)) {
        return this.cacheExecutableResult(configured, inConfiguredDir);
      }
    }

    const bundledPath = path.join(this.projectRootDir, 'bin', 'scrcpy', 'scrcpy.exe');
    if (this.fileExists(bundledPath)) {
      return this.cacheExecutableResult(configured, bundledPath);
    }

    const lookupCmd = this.platform === 'win32' ? 'where' : 'which';
    try {
      const { stdout } = await this.execRunner(lookupCmd, [exeName], 3000);
      const firstLine = stdout
        .split(/\r?\n/)
        .map((line) => line.trim())
        .find((line) => line.length > 0);
      if (firstLine) {
        return this.cacheExecutableResult(configured, firstLine);
      }
    } catch {
      // PATH に存在しない場合
    }

    return this.cacheExecutableResult(configured, null);
  }

  resolveAdbCommand(scrcpyExePath: string | null): string {
    const adbName = this.platform === 'win32' ? 'adb.exe' : 'adb';
    if (scrcpyExePath && (scrcpyExePath.includes('/') || scrcpyExePath.includes('\\'))) {
      const siblingAdb = path.join(path.dirname(scrcpyExePath), adbName);
      if (this.fileExists(siblingAdb)) {
        return siblingAdb;
      }
    }
    const bundledAdb = path.join(this.projectRootDir, 'bin', 'scrcpy', adbName);
    if (this.fileExists(bundledAdb)) {
      return bundledAdb;
    }
    if (this.platform === 'win32' && process.env.LOCALAPPDATA) {
      const sdkAdb = path.join(process.env.LOCALAPPDATA, 'Android', 'Sdk', 'platform-tools', adbName);
      if (this.fileExists(sdkAdb)) {
        return sdkAdb;
      }
    }
    return 'adb';
  }

  /**
   * scrcpy-server 実行ファイルパスを解決する（scrcpy.exe と同フォルダ → pc/bin/scrcpy/scrcpy-server）。
   */
  resolveScrcpyServerPath(scrcpyExePath: string | null): string | null {
    if (scrcpyExePath && (scrcpyExePath.includes('/') || scrcpyExePath.includes('\\'))) {
      const siblingServer = path.join(path.dirname(scrcpyExePath), 'scrcpy-server');
      if (this.fileExists(siblingServer)) {
        return siblingServer;
      }
    }
    const bundledServer = path.join(this.projectRootDir, 'bin', 'scrcpy', 'scrcpy-server');
    if (this.fileExists(bundledServer)) {
      return bundledServer;
    }
    return null;
  }

  /** 実機の ADB シリアル（emulator-* は除外。hints があれば端末に合うものを優先） */
  getPreferredAdbSerial(
    status: ScrcpyStatus = this.cachedStatus,
    hints: AdbSerialHints = {}
  ): string | null {
    return pickPreferredAdbSerial(status.adbDevices, hints);
  }

  private async detectAdbDevices(
    scrcpyExePath: string | null
  ): Promise<{ adbAvailable: boolean; adbDevices: string[] }> {
    const adbCmd = this.resolveAdbCommand(scrcpyExePath);
    try {
      const { stdout } = await this.execRunner(adbCmd, ['devices'], 5000);
      return {
        adbAvailable: true,
        adbDevices: filterPhysicalAdbDevices(parseAdbDevicesOutput(stdout))
      };
    } catch {
      return {
        adbAvailable: false,
        adbDevices: []
      };
    }
  }

  private buildGuideMessage(
    installed: boolean,
    adbAvailable: boolean,
    adbDevices: string[]
  ): string | null {
    if (!installed) {
      return (
        'scrcpy.exe が見つかりませんでした。Windows 版 scrcpy をダウンロードして ' +
        '「linkflow/pc/bin/scrcpy/scrcpy.exe」に配置するか、設定タブでパスを指定してください。'
      );
    }
    if (!adbAvailable) {
      return (
        'scrcpy は見つかりましたが adb が利用できません。scrcpy と同じフォルダに adb.exe があるか確認してください。'
      );
    }
    if (adbDevices.length === 0) {
      return (
        'β版機能利用のための設定: スマートフォンで「開発者向けオプション → ワイヤレスデバッグ」を ON にして、' +
        '設定の「ワイヤレス ADB（β版）」からペアリング・接続してください（USB 接続後の Wi-Fi 接続切り替えも使えます）。'
      );
    }
    return null;
  }

  async refreshStatus(): Promise<ScrcpyStatus> {
    const executablePath = await this.resolveExecutablePath();
    const installed = executablePath !== null;
    const { adbAvailable, adbDevices } = await this.detectAdbDevices(executablePath);
    const guideMessage = this.buildGuideMessage(installed, adbAvailable, adbDevices);

    const status: ScrcpyStatus = {
      installed,
      executablePath,
      running: this.child !== null && !this.child.killed,
      cursorRunning: false,
      adbAvailable,
      adbDevices,
      guideMessage,
      lastError: this.lastError
    };
    this.cachedStatus = status;
    return this.getCachedStatus();
  }

  async getStatus(): Promise<ScrcpyStatus> {
    return this.refreshStatus();
  }

  private validateHostPort(rawHostPort: string): string {
    const trimmed = rawHostPort.trim();
    if (!trimmed || /\s/.test(trimmed)) {
      throw new Error('接続先アドレス（IP:ポート）を正しく入力してください。');
    }
    return trimmed.includes(':') ? trimmed : `${trimmed}:5555`;
  }

  /**
   * ワイヤレスデバッグの初回ペアリングを実行する（adb pair IP:ポート ペアリングコード）。
   */
  async adbPair(hostPort: string, pairingCode: string): Promise<{ ok: boolean; output: string }> {
    const normalizedAddr = this.validateHostPort(hostPort);
    const cleanCode = pairingCode.trim();
    if (!/^\d{4,12}$/.test(cleanCode)) {
      throw new Error('ペアリングコードは数字のみで入力してください（例: 123456）。');
    }

    const exe = await this.resolveExecutablePath();
    const adbCmd = this.resolveAdbCommand(exe);
    try {
      const { stdout, stderr } = await this.execRunner(
        adbCmd,
        ['pair', normalizedAddr, cleanCode],
        15000
      );
      const output = `${stdout} ${stderr}`.trim();
      const ok = /successfully\s+paired/i.test(output) || !/failed|error/i.test(output);
      if (!ok) {
        throw new Error(output || 'ワイヤレス ADB ペアリングに失敗しました。');
      }
      this.lastError = null;
      await this.refreshStatus();
      return { ok: true, output: output || 'ペアリングに成功しました' };
    } catch (err) {
      const msg = err instanceof Error ? err.message : String(err);
      this.lastError = msg;
      this.onStatusChanged?.(this.getCachedStatus());
      throw new Error(msg);
    }
  }

  /**
   * ワイヤレス ADB 端末へ接続する（adb connect IP:ポート）。
   */
  async adbConnect(hostPort: string): Promise<ScrcpyStatus> {
    const normalizedAddr = this.validateHostPort(hostPort);
    const exe = await this.resolveExecutablePath();
    const adbCmd = this.resolveAdbCommand(exe);

    try {
      const { stdout, stderr } = await this.execRunner(adbCmd, ['connect', normalizedAddr], 10000);
      const output = `${stdout} ${stderr}`.trim();
      if (/cannot\s+connect|failed\s+to\s+connect|unable\s+to\s+connect|refused/i.test(output)) {
        throw new Error(`ADB 接続失敗 (${normalizedAddr}): ${output}`);
      }
      this.lastError = null;
      const updated = await this.refreshStatus();
      this.onStatusChanged?.(updated);
      return updated;
    } catch (err) {
      const msg = err instanceof Error ? err.message : String(err);
      this.lastError = msg;
      const updated = await this.refreshStatus();
      this.onStatusChanged?.(updated);
      throw new Error(msg);
    }
  }

  /**
   * ワイヤレス ADB 接続を切断する。
   */
  async adbDisconnect(hostPort?: string): Promise<ScrcpyStatus> {
    const exe = await this.resolveExecutablePath();
    const adbCmd = this.resolveAdbCommand(exe);
    const args = hostPort && hostPort.trim() ? ['disconnect', hostPort.trim()] : ['disconnect'];
    try {
      await this.execRunner(adbCmd, args, 5000);
      this.lastError = null;
    } catch {
      // 未接続時でも状態更新
    }
    const updated = await this.refreshStatus();
    this.onStatusChanged?.(updated);
    return updated;
  }

  /**
   * USB 接続中の端末で adb tcpip 5555 を有効化し、必要なら <targetIp>:5555 へ接続する。
   */
  async enableTcpip5555(targetIp?: string): Promise<{
    ok: boolean;
    address: string | null;
    status: ScrcpyStatus;
    detail: string;
  }> {
    const status = await this.refreshStatus();
    const usbSerial =
      status.adbDevices.find((d) => !d.includes(':')) ?? status.adbDevices[0];
    if (!usbSerial) {
      throw new Error(
        'USB デバッグで接続された端末が見つかりません。USB ケーブルで繋いでからもう一度お試しください。'
      );
    }

    const exe = status.executablePath;
    const adbCmd = this.resolveAdbCommand(exe);
    await this.execRunner(adbCmd, ['-s', usbSerial, 'tcpip', '5555'], 8000);

    const cleanIp = targetIp?.trim().replace(/:.*$/, '');
    if (cleanIp) {
      await new Promise((resolve) => setTimeout(resolve, 1200));
      const connectAddr = `${cleanIp}:5555`;
      try {
        const nextStatus = await this.adbConnect(connectAddr);
        return {
          ok: true,
          address: connectAddr,
          status: nextStatus,
          detail: `${connectAddr} でワイヤレス接続に切り替えました（USB を抜いても使えます）`
        };
      } catch (err) {
        const fallbackStatus = await this.refreshStatus();
        return {
          ok: true,
          address: connectAddr,
          status: fallbackStatus,
          detail: `ポート 5555 を開きました。上の接続ボタンから ${connectAddr} へ接続してください（${
            err instanceof Error ? err.message : String(err)
          }）`
        };
      }
    }

    const nextStatus = await this.refreshStatus();
    this.onStatusChanged?.(nextStatus);
    return {
      ok: true,
      address: null,
      status: nextStatus,
      detail: 'ADB の Wi-Fi 待機ポート (5555) を有効にしました'
    };
  }

  private pickTargetSerial(status: ScrcpyStatus, explicitSerial?: string): string {
    const serial = explicitSerial ?? pickPreferredAdbSerial(status.adbDevices, this.adbHints);
    if (!serial) {
      const msg =
        'ADB 接続された Android 端末が見つかりません。ワイヤレスデバッグ接続または USB デバッグ接続を行ってから再度お試しください。';
      this.lastError = msg;
      this.cachedStatus = { ...status, lastError: msg };
      this.onStatusChanged?.(this.getCachedStatus());
      throw new Error(msg);
    }
    return serial;
  }

  private stopMirrorProcess(): void {
    const proc = this.child;
    this.child = null;
    if (proc && !proc.killed) {
      try {
        proc.kill();
      } catch {
        // 終了時エラーは無視
      }
    }
  }

  async launch(options?: { serial?: string; audioEnabled?: boolean }): Promise<ScrcpyStatus> {
    const status = await this.refreshStatus();
    if (this.child && !this.child.killed) {
      return status;
    }

    if (!status.installed || !status.executablePath) {
      const msg =
        status.guideMessage ??
        'scrcpy.exe が見つからないため起動できません。設定または配置フォルダを確認してください。';
      this.lastError = msg;
      this.cachedStatus = { ...status, lastError: msg };
      this.onStatusChanged?.(this.getCachedStatus());
      throw new Error(msg);
    }

    const serial = this.pickTargetSerial(status, options?.serial);

    const audioEnabled = options?.audioEnabled ?? this.getSettings().scrcpyAudioEnabled;
    const args = ['--window-title', 'LinkFlow (スマートフォン)', '-s', serial, '--keyboard=uhid'];
    if (!audioEnabled) {
      args.push('--no-audio');
    }

    const stderrChunks: string[] = [];
    const child = this.spawnRunner(status.executablePath, args);
    this.child = child;
    this.lastError = null;

    child.stderr?.on('data', (chunk) => {
      stderrChunks.push(typeof chunk === 'string' ? chunk : chunk.toString('utf8'));
    });

    child.on('error', (err) => {
      if (this.child === child) {
        this.child = null;
      }
      this.lastError = `scrcpy 起動エラー: ${err.message}`;
      void this.refreshStatus().then((updated) => {
        this.onStatusChanged?.(updated);
      });
    });

    child.on('exit', (code) => {
      if (this.child === child) {
        this.child = null;
      }
      if (code !== null && code !== 0) {
        const stderrText = stderrChunks.join('').trim();
        this.lastError = stderrText
          ? `scrcpy が終了しました (code=${code}): ${stderrText.slice(0, 300)}`
          : `scrcpy が終了しました (終了コード ${code})`;
      }
      void this.refreshStatus().then((updated) => {
        this.onStatusChanged?.(updated);
      });
    });

    this.cachedStatus = {
      ...status,
      running: true,
      cursorRunning: false,
      lastError: null
    };
    this.onStatusChanged?.(this.getCachedStatus());
    return this.getCachedStatus();
  }

  async stop(): Promise<ScrcpyStatus> {
    this.stopMirrorProcess();
    const updated = await this.refreshStatus();
    this.onStatusChanged?.(updated);
    return updated;
  }

  shutdown(): void {
    this.stopMirrorProcess();
    this.cachedStatus = {
      ...this.cachedStatus,
      running: false,
      cursorRunning: false
    };
  }
}
