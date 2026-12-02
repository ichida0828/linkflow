import { execFile, spawn } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { parseAdbDevicesOutput } from './apkInstaller';
import type { AppSettings, ScrcpyStatus } from './types';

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
export class ScrcpyManager {
  private readonly getSettings: () => AppSettings;
  private readonly projectRootDir: string;
  private readonly fileExists: (filePath: string) => boolean;
  private readonly execRunner: ExecRunner;
  private readonly spawnRunner: SpawnRunner;
  private readonly platform: NodeJS.Platform;
  private readonly onStatusChanged?: (status: ScrcpyStatus) => void;

  private child: ScrcpyChildProcessLike | null = null;
  private cursorChild: ScrcpyChildProcessLike | null = null;
  private lastError: string | null = null;
  private cachedStatus: ScrcpyStatus = {
    installed: false,
    executablePath: null,
    running: false,
    cursorRunning: false,
    adbAvailable: false,
    adbDevices: [],
    guideMessage:
      'scrcpy の状態を確認してください（PayPay と両立するユーザー補助不要の画面操作・カーソルに利用します）。',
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

  getCachedStatus(): ScrcpyStatus {
    return {
      ...this.cachedStatus,
      adbDevices: [...this.cachedStatus.adbDevices]
    };
  }

  /**
   * 設定パス → pc/bin/scrcpy/scrcpy.exe → PATH の順に scrcpy 実行ファイルを探索する。
   */
  async resolveExecutablePath(): Promise<string | null> {
    const exeName = this.platform === 'win32' ? 'scrcpy.exe' : 'scrcpy';
    const configured = this.getSettings().scrcpyPath?.trim();

    if (configured) {
      if (this.fileExists(configured)) {
        return configured;
      }
      const inConfiguredDir = path.join(configured, exeName);
      if (this.fileExists(inConfiguredDir)) {
        return inConfiguredDir;
      }
    }

    const bundledPath = path.join(this.projectRootDir, 'bin', 'scrcpy', 'scrcpy.exe');
    if (this.fileExists(bundledPath)) {
      return bundledPath;
    }

    const lookupCmd = this.platform === 'win32' ? 'where' : 'which';
    try {
      const { stdout } = await this.execRunner(lookupCmd, [exeName], 3000);
      const firstLine = stdout
        .split(/\r?\n/)
        .map((line) => line.trim())
        .find((line) => line.length > 0);
      if (firstLine) {
        return firstLine;
      }
    } catch {
      // PATH に存在しない場合
    }

    return null;
  }

  private resolveAdbCommand(scrcpyExePath: string | null): string {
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

  private async detectAdbDevices(
    scrcpyExePath: string | null
  ): Promise<{ adbAvailable: boolean; adbDevices: string[] }> {
    const adbCmd = this.resolveAdbCommand(scrcpyExePath);
    try {
      const { stdout } = await this.execRunner(adbCmd, ['devices'], 5000);
      return {
        adbAvailable: true,
        adbDevices: parseAdbDevicesOutput(stdout)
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
        'PayPay と両立する推奨設定: Xperia で「開発者向けオプション → ワイヤレスデバッグ」を ON にして、' +
        '上の「ワイヤレス ADB 接続」からペアリング・接続してください（USB 接続後の「Wi-Fi (5555) 固定化」も使えます）。'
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
      cursorRunning: this.cursorChild !== null && !this.cursorChild.killed,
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
    const serial = explicitSerial ?? status.adbDevices[0];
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

  private stopProcessRef(which: 'mirror' | 'cursor'): void {
    const proc = which === 'mirror' ? this.child : this.cursorChild;
    if (which === 'mirror') {
      this.child = null;
    } else {
      this.cursorChild = null;
    }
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
    // 排他制御: カーソル専用プロセスが起動中なら先に停止
    this.stopProcessRef('cursor');

    const audioEnabled = options?.audioEnabled ?? this.getSettings().scrcpyAudioEnabled;
    const args = ['--window-title', 'LinkFlow (Xperia)', '-s', serial, '--keyboard=uhid'];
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

  /**
   * ユーザー補助不要・PayPay 両立の UHID 仮想マウス/キーボード専用シームレスカーソルを起動する。
   */
  async launchSeamlessCursor(options?: { serial?: string }): Promise<ScrcpyStatus> {
    const status = await this.refreshStatus();
    if (this.cursorChild && !this.cursorChild.killed) {
      return status;
    }

    if (!status.installed || !status.executablePath) {
      const msg =
        status.guideMessage ??
        'scrcpy.exe が見つからないためシームレスカーソルを起動できません。';
      this.lastError = msg;
      this.cachedStatus = { ...status, lastError: msg };
      this.onStatusChanged?.(this.getCachedStatus());
      throw new Error(msg);
    }

    const serial = this.pickTargetSerial(status, options?.serial);
    // 映像ありミラーリングが起動中なら先に停止
    this.stopProcessRef('mirror');

    const args = [
      '-s',
      serial,
      '--no-video',
      '--no-audio',
      '--mouse=uhid',
      '--keyboard=uhid',
      '--window-title',
      'LinkFlow シームレスカーソル (左AltでPCへ戻る)',
      '--window-width',
      '520',
      '--window-height',
      '220'
    ];

    const stderrChunks: string[] = [];
    const proc = this.spawnRunner(status.executablePath, args);
    this.cursorChild = proc;
    this.lastError = null;

    proc.stderr?.on('data', (chunk) => {
      stderrChunks.push(typeof chunk === 'string' ? chunk : chunk.toString('utf8'));
    });

    proc.on('error', (err) => {
      if (this.cursorChild === proc) {
        this.cursorChild = null;
      }
      this.lastError = `UHID シームレスカーソル起動エラー: ${err.message}`;
      void this.refreshStatus().then((updated) => {
        this.onStatusChanged?.(updated);
      });
    });

    proc.on('exit', (code) => {
      if (this.cursorChild === proc) {
        this.cursorChild = null;
      }
      if (code !== null && code !== 0) {
        const stderrText = stderrChunks.join('').trim();
        this.lastError = stderrText
          ? `UHID シームレスカーソルが終了しました (code=${code}): ${stderrText.slice(0, 300)}`
          : `UHID シームレスカーソルが終了しました (終了コード ${code})`;
      }
      void this.refreshStatus().then((updated) => {
        this.onStatusChanged?.(updated);
      });
    });

    this.cachedStatus = {
      ...status,
      running: false,
      cursorRunning: true,
      lastError: null
    };
    this.onStatusChanged?.(this.getCachedStatus());
    return this.getCachedStatus();
  }

  async stop(): Promise<ScrcpyStatus> {
    this.stopProcessRef('mirror');
    const updated = await this.refreshStatus();
    this.onStatusChanged?.(updated);
    return updated;
  }

  async stopSeamlessCursor(): Promise<ScrcpyStatus> {
    this.stopProcessRef('cursor');
    const updated = await this.refreshStatus();
    this.onStatusChanged?.(updated);
    return updated;
  }

  shutdown(): void {
    this.stopProcessRef('mirror');
    this.stopProcessRef('cursor');
    this.cachedStatus = {
      ...this.cachedStatus,
      running: false,
      cursorRunning: false
    };
  }
}
