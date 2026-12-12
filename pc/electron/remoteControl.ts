import { spawn, type ChildProcessWithoutNullStreams } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import readline from 'node:readline';
import { isValidRemoteInput, type RemoteInputCommand } from './protocol';
import type { AppSettings } from './types';

export class RemotePowerControlDisabledError extends Error {
  constructor(message = 'リモート電源操作（ロック／スリープ）は設定で無効化されています。') {
    super(message);
    this.name = 'RemotePowerControlDisabledError';
  }
}

export class InvalidRemoteInputError extends Error {
  constructor(message = 'リモート入力コマンドの形式が不正です。') {
    super(message);
    this.name = 'InvalidRemoteInputError';
  }
}

export interface RemoteInputRunner {
  execute(command: RemoteInputCommand): Promise<void>;
  shutdown(): Promise<void>;
  warmup?(): Promise<void>;
}

export interface RemoteWorkerProcessLike {
  killed?: boolean;
  stdin: {
    writable: boolean;
    write(chunk: string, encoding?: BufferEncoding): boolean;
    end(): void;
  };
  stdout: NodeJS.ReadableStream;
  stderr?: NodeJS.ReadableStream | null;
  kill(signal?: NodeJS.Signals | number): boolean;
  on(event: 'exit', listener: (code: number | null, signal: NodeJS.Signals | null) => void): this;
  on(event: 'error', listener: (err: Error) => void): this;
  once(event: 'exit', listener: (code: number | null, signal: NodeJS.Signals | null) => void): this;
}

export type SpawnRemoteWorkerRunner = () => RemoteWorkerProcessLike;

export interface PowerShellRemoteInputRunnerOptions {
  platform?: NodeJS.Platform;
  spawnRunner?: SpawnRemoteWorkerRunner;
  startupTimeoutMs?: number;
  commandTimeoutMs?: number;
  /** 無操作が続いたときに常駐 PowerShell ワーカーを自動終了する時間（ms、0 以下で無効、既定 3 分） */
  idleTimeoutMs?: number;
}

/**
 * 常駐 PowerShell + C# Win32 入力ワーカー用のスクリプトを生成する。
 * stdin からタブ区切りコマンド (<seq>\t<action>\t...) を受け取り、
 * C# ループ内で直接 user32.dll / powrprof.dll を呼び出して OK/ERR を返す。
 * （PowerShell 側の ConvertFrom-Json オーバーヘッドを排除し、ENAMETOOLONG 対策で -File 実行する）
 */
export function buildPowerShellWorkerScript(): string {
  return `
$ErrorActionPreference = 'Stop'
[Console]::InputEncoding = [System.Text.Encoding]::UTF8
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8

Add-Type -TypeDefinition @'
using System;
using System.Collections.Generic;
using System.Globalization;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;

public static class LinkFlowWin32Input {
    [StructLayout(LayoutKind.Sequential)]
    public struct POINT {
        public int X;
        public int Y;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct INPUT {
        public uint type;
        public INPUTUNION u;
    }

    [StructLayout(LayoutKind.Explicit)]
    public struct INPUTUNION {
        [FieldOffset(0)] public MOUSEINPUT mi;
        [FieldOffset(0)] public KEYBDINPUT ki;
        [FieldOffset(0)] public HARDWAREINPUT hi;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct MOUSEINPUT {
        public int dx;
        public int dy;
        public uint mouseData;
        public uint dwFlags;
        public uint time;
        public IntPtr dwExtraInfo;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct KEYBDINPUT {
        public ushort wVk;
        public ushort wScan;
        public uint dwFlags;
        public uint time;
        public IntPtr dwExtraInfo;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct HARDWAREINPUT {
        public uint uMsg;
        public ushort wParamL;
        public ushort wParamH;
    }

    [DllImport("user32.dll", SetLastError = true)]
    public static extern uint SendInput(uint nInputs, INPUT[] pInputs, int cbSize);

    [DllImport("user32.dll", SetLastError = true)]
    public static extern bool GetCursorPos(out POINT lpPoint);

    [DllImport("user32.dll", SetLastError = true)]
    public static extern bool SetCursorPos(int X, int Y);

    [DllImport("user32.dll", SetLastError = true)]
    public static extern int GetSystemMetrics(int nIndex);

    [DllImport("user32.dll", SetLastError = true)]
    public static extern bool SetProcessDpiAwarenessContext(IntPtr value);

    [DllImport("user32.dll", SetLastError = true)]
    public static extern bool SetProcessDPIAware();

    [DllImport("user32.dll", SetLastError = true)]
    public static extern bool LockWorkStation();

    [DllImport("powrprof.dll", SetLastError = true)]
    public static extern bool SetSuspendState(bool hibernate, bool forceCritical, bool disableWakeEvent);

    private const uint INPUT_MOUSE = 0;
    private const uint INPUT_KEYBOARD = 1;
    private const uint KEYEVENTF_EXTENDEDKEY = 0x0001;
    private const uint KEYEVENTF_KEYUP = 0x0002;
    private const uint KEYEVENTF_UNICODE = 0x0004;

    private const uint MOUSEEVENTF_MOVE = 0x0001;
    private const uint MOUSEEVENTF_LEFTDOWN = 0x0002;
    private const uint MOUSEEVENTF_LEFTUP = 0x0004;
    private const uint MOUSEEVENTF_RIGHTDOWN = 0x0008;
    private const uint MOUSEEVENTF_RIGHTUP = 0x0010;
    private const uint MOUSEEVENTF_MIDDLEDOWN = 0x0020;
    private const uint MOUSEEVENTF_MIDDLEUP = 0x0040;
    private const uint MOUSEEVENTF_WHEEL = 0x0800;
    private const uint MOUSEEVENTF_HWHEEL = 0x01000;
    private const uint MOUSEEVENTF_ABSOLUTE = 0x8000;
    private const uint MOUSEEVENTF_VIRTUALDESK = 0x4000;

    private const int SM_XVIRTUALSCREEN = 76;
    private const int SM_YVIRTUALSCREEN = 77;
    private const int SM_CXVIRTUALSCREEN = 78;
    private const int SM_CYVIRTUALSCREEN = 79;

    public static void InitDpi() {
        try {
            // DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2 = -4
            if (!SetProcessDpiAwarenessContext(new IntPtr(-4))) {
                SetProcessDPIAware();
            }
        } catch {
            try {
                SetProcessDPIAware();
            } catch {
                // Ignore on unsupported environments
            }
        }
    }

    public static void MoveMouseRelative(int dx, int dy) {
        POINT pt;
        if (!GetCursorPos(out pt)) return;
        int vLeft = GetSystemMetrics(SM_XVIRTUALSCREEN);
        int vTop = GetSystemMetrics(SM_YVIRTUALSCREEN);
        int vWidth = Math.Max(1, GetSystemMetrics(SM_CXVIRTUALSCREEN));
        int vHeight = Math.Max(1, GetSystemMetrics(SM_CYVIRTUALSCREEN));
        int nextX = Math.Max(vLeft, Math.Min(vLeft + vWidth - 1, pt.X + dx));
        int nextY = Math.Max(vTop, Math.Min(vTop + vHeight - 1, pt.Y + dy));
        SetCursorPos(nextX, nextY);
    }

    private static double ClampRatio(double ratio) {
        if (double.IsNaN(ratio) || double.IsInfinity(ratio)) return 0.0;
        if (ratio < 0.0) return 0.0;
        if (ratio > 1.0) return 1.0;
        return ratio;
    }

    private static int RatioToNormalizedCoord(double ratio) {
        int coord = (int)Math.Round(ClampRatio(ratio) * 65535.0);
        if (coord < 0) return 0;
        if (coord > 65535) return 65535;
        return coord;
    }

    public static void MoveMouseAbsolute(double xRatio, double yRatio) {
        int nx = RatioToNormalizedCoord(xRatio);
        int ny = RatioToNormalizedCoord(yRatio);
        INPUT[] inputs = new INPUT[] {
            new INPUT {
                type = INPUT_MOUSE,
                u = new INPUTUNION {
                    mi = new MOUSEINPUT {
                        dx = nx,
                        dy = ny,
                        dwFlags = MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK
                    }
                }
            }
        };
        SendInput(1, inputs, Marshal.SizeOf(typeof(INPUT)));
    }

    public static void ClickMouseAbsolute(double xRatio, double yRatio, string button, bool doubleClick) {
        MoveMouseAbsolute(xRatio, yRatio);
        ClickMouse(button, doubleClick);
    }

    public static void DragMouseAbsolute(double sx, double sy, double ex, double ey) {
        MoveMouseAbsolute(sx, sy);
        Thread.Sleep(10);
        INPUT[] downInput = new INPUT[] {
            new INPUT { type = INPUT_MOUSE, u = new INPUTUNION { mi = new MOUSEINPUT { dwFlags = MOUSEEVENTF_LEFTDOWN } } }
        };
        SendInput(1, downInput, Marshal.SizeOf(typeof(INPUT)));

        const int steps = 8;
        double csx = ClampRatio(sx);
        double csy = ClampRatio(sy);
        double cex = ClampRatio(ex);
        double cey = ClampRatio(ey);
        for (int i = 1; i <= steps; i++) {
            double t = (double)i / steps;
            MoveMouseAbsolute(csx + (cex - csx) * t, csy + (cey - csy) * t);
            Thread.Sleep(8);
        }

        Thread.Sleep(10);
        INPUT[] upInput = new INPUT[] {
            new INPUT { type = INPUT_MOUSE, u = new INPUTUNION { mi = new MOUSEINPUT { dwFlags = MOUSEEVENTF_LEFTUP } } }
        };
        SendInput(1, upInput, Marshal.SizeOf(typeof(INPUT)));
    }

    private static void ResolveMouseButtonFlags(string button, out uint downFlag, out uint upFlag) {
        downFlag = MOUSEEVENTF_LEFTDOWN;
        upFlag = MOUSEEVENTF_LEFTUP;
        if (button == "right") {
            downFlag = MOUSEEVENTF_RIGHTDOWN;
            upFlag = MOUSEEVENTF_RIGHTUP;
        } else if (button == "middle") {
            downFlag = MOUSEEVENTF_MIDDLEDOWN;
            upFlag = MOUSEEVENTF_MIDDLEUP;
        }
    }

    public static void SetMouseButton(string button, bool down) {
        uint downFlag;
        uint upFlag;
        ResolveMouseButtonFlags(button, out downFlag, out upFlag);
        INPUT[] inputs = new INPUT[] {
            new INPUT {
                type = INPUT_MOUSE,
                u = new INPUTUNION { mi = new MOUSEINPUT { dwFlags = down ? downFlag : upFlag } }
            }
        };
        SendInput(1, inputs, Marshal.SizeOf(typeof(INPUT)));
    }

    public static void ClickMouse(string button, bool doubleClick) {
        uint downFlag;
        uint upFlag;
        ResolveMouseButtonFlags(button, out downFlag, out upFlag);

        int count = doubleClick ? 2 : 1;
        INPUT[] inputs = new INPUT[count * 2];
        for (int i = 0; i < count; i++) {
            inputs[i * 2] = new INPUT { type = INPUT_MOUSE, u = new INPUTUNION { mi = new MOUSEINPUT { dwFlags = downFlag } } };
            inputs[i * 2 + 1] = new INPUT { type = INPUT_MOUSE, u = new INPUTUNION { mi = new MOUSEINPUT { dwFlags = upFlag } } };
        }
        SendInput((uint)inputs.Length, inputs, Marshal.SizeOf(typeof(INPUT)));
    }

    public static void ScrollMouse(int dx, int dy) {
        int n = (dx != 0 ? 1 : 0) + (dy != 0 ? 1 : 0);
        if (n == 0) return;
        INPUT[] inputs = new INPUT[n];
        int idx = 0;
        if (dy != 0) {
            inputs[idx++] = new INPUT {
                type = INPUT_MOUSE,
                u = new INPUTUNION { mi = new MOUSEINPUT { dwFlags = MOUSEEVENTF_WHEEL, mouseData = unchecked((uint)dy) } }
            };
        }
        if (dx != 0) {
            inputs[idx++] = new INPUT {
                type = INPUT_MOUSE,
                u = new INPUTUNION { mi = new MOUSEINPUT { dwFlags = MOUSEEVENTF_HWHEEL, mouseData = unchecked((uint)dx) } }
            };
        }
        SendInput((uint)inputs.Length, inputs, Marshal.SizeOf(typeof(INPUT)));
    }

    public static void SendUnicodeTextFromBase64(string base64Text) {
        if (string.IsNullOrEmpty(base64Text)) return;
        byte[] bytes = Convert.FromBase64String(base64Text);
        string text = Encoding.UTF8.GetString(bytes);
        SendUnicodeText(text);
    }

    public static void SendUnicodeText(string text) {
        if (string.IsNullOrEmpty(text)) return;
        var list = new List<INPUT>(text.Length * 2);
        foreach (char c in text) {
            if (c == '\\r') continue;
            if (c == '\\n') {
                list.Add(MakeKey(0x0D, false, false));
                list.Add(MakeKey(0x0D, true, false));
                continue;
            }
            list.Add(new INPUT {
                type = INPUT_KEYBOARD,
                u = new INPUTUNION { ki = new KEYBDINPUT { wVk = 0, wScan = (ushort)c, dwFlags = KEYEVENTF_UNICODE } }
            });
            list.Add(new INPUT {
                type = INPUT_KEYBOARD,
                u = new INPUTUNION { ki = new KEYBDINPUT { wVk = 0, wScan = (ushort)c, dwFlags = KEYEVENTF_UNICODE | KEYEVENTF_KEYUP } }
            });
        }
        if (list.Count > 0) {
            SendInput((uint)list.Count, list.ToArray(), Marshal.SizeOf(typeof(INPUT)));
        }
    }

    private static INPUT MakeKey(ushort vk, bool up, bool extended) {
        uint flags = (up ? KEYEVENTF_KEYUP : 0u) | (extended ? KEYEVENTF_EXTENDEDKEY : 0u);
        return new INPUT {
            type = INPUT_KEYBOARD,
            u = new INPUTUNION { ki = new KEYBDINPUT { wVk = vk, dwFlags = flags } }
        };
    }

    public static void SendSingleKey(ushort vk, bool extended) {
        INPUT[] inputs = new INPUT[] { MakeKey(vk, false, extended), MakeKey(vk, true, extended) };
        SendInput((uint)inputs.Length, inputs, Marshal.SizeOf(typeof(INPUT)));
    }

    public static void SendCombo(ushort modVk, ushort keyVk, bool modExtended) {
        INPUT[] inputs = new INPUT[] {
            MakeKey(modVk, false, modExtended),
            MakeKey(keyVk, false, false),
            MakeKey(keyVk, true, false),
            MakeKey(modVk, true, modExtended)
        };
        SendInput((uint)inputs.Length, inputs, Marshal.SizeOf(typeof(INPUT)));
    }

    private static void ExecuteKeyPress(string key) {
        switch (key) {
            case "enter": SendSingleKey(0x0D, false); break;
            case "backspace": SendSingleKey(0x08, false); break;
            case "tab": SendSingleKey(0x09, false); break;
            case "escape": SendSingleKey(0x1B, false); break;
            case "up": SendSingleKey(0x26, true); break;
            case "down": SendSingleKey(0x28, true); break;
            case "left": SendSingleKey(0x25, true); break;
            case "right": SendSingleKey(0x27, true); break;
            case "space": SendSingleKey(0x20, false); break;
            case "copy": SendCombo(0x11, 0x43, false); break;
            case "paste": SendCombo(0x11, 0x56, false); break;
            case "undo": SendCombo(0x11, 0x5A, false); break;
            case "select_all": SendCombo(0x11, 0x41, false); break;
            case "alt_tab": SendCombo(0x12, 0x09, false); break;
            case "win_d": SendCombo(0x5B, 0x44, true); break;
            default: throw new ArgumentException("Unsupported key: " + key);
        }
    }

    private static void ExecuteMedia(string command) {
        switch (command) {
            case "play_pause": SendSingleKey(0xB3, true); break;
            case "next": SendSingleKey(0xB0, true); break;
            case "prev": SendSingleKey(0xB1, true); break;
            case "vol_up": SendSingleKey(0xAF, true); break;
            case "vol_down": SendSingleKey(0xAE, true); break;
            case "vol_mute": SendSingleKey(0xAD, true); break;
            default: throw new ArgumentException("Unsupported media command: " + command);
        }
    }

    private static void ExecutePower(string command) {
        switch (command) {
            case "lock": LockWorkStation(); break;
            case "sleep": SetSuspendState(false, false, false); break;
            default: throw new ArgumentException("Unsupported power command: " + command);
        }
    }

    private static int ParseInt(string s) {
        return int.Parse(s, NumberStyles.Integer, CultureInfo.InvariantCulture);
    }

    private static double ParseDouble(string s) {
        return double.Parse(s, NumberStyles.Float, CultureInfo.InvariantCulture);
    }

    private static string SanitizeErrorMessage(string msg) {
        if (string.IsNullOrEmpty(msg)) return "Win32 input error";
        return msg.Replace('\\r', ' ').Replace('\\n', ' ').Replace('\\t', ' ').Trim();
    }

    public static void RunLoop() {
        InitDpi();
        Console.Out.WriteLine("READY");
        Console.Out.Flush();

        while (true) {
            string line = Console.In.ReadLine();
            if (line == null) break;
            if (string.IsNullOrWhiteSpace(line)) continue;

            string[] parts = line.Split('\\t');
            if (parts.Length < 2) continue;

            string seq = parts[0];
            string action = parts[1];
            if (action == "__exit__") {
                Console.Out.WriteLine("OK\\t" + seq);
                Console.Out.Flush();
                break;
            }

            try {
                switch (action) {
                    case "mouse_move": {
                        int dx = ParseInt(parts[2]);
                        int dy = ParseInt(parts[3]);
                        MoveMouseRelative(dx, dy);
                        break;
                    }
                    case "mouse_click": {
                        string button = parts[2];
                        bool dbl = parts.Length > 3 && parts[3] == "1";
                        ClickMouse(button, dbl);
                        break;
                    }
                    case "mouse_button": {
                        string button = parts[2];
                        bool down = parts.Length > 3 && parts[3] == "1";
                        SetMouseButton(button, down);
                        break;
                    }
                    case "mouse_scroll": {
                        int dx = ParseInt(parts[2]);
                        int dy = ParseInt(parts[3]);
                        ScrollMouse(dx, dy);
                        break;
                    }
                    case "mouse_abs_move": {
                        double xRatio = ParseDouble(parts[2]);
                        double yRatio = ParseDouble(parts[3]);
                        MoveMouseAbsolute(xRatio, yRatio);
                        break;
                    }
                    case "mouse_abs_click": {
                        double xRatio = ParseDouble(parts[2]);
                        double yRatio = ParseDouble(parts[3]);
                        string button = parts[4];
                        bool dbl = parts.Length > 5 && parts[5] == "1";
                        ClickMouseAbsolute(xRatio, yRatio, button, dbl);
                        break;
                    }
                    case "mouse_drag": {
                        double sx = ParseDouble(parts[2]);
                        double sy = ParseDouble(parts[3]);
                        double ex = ParseDouble(parts[4]);
                        double ey = ParseDouble(parts[5]);
                        DragMouseAbsolute(sx, sy, ex, ey);
                        break;
                    }
                    case "text_input": {
                        string b64 = parts.Length > 2 ? parts[2] : "";
                        SendUnicodeTextFromBase64(b64);
                        break;
                    }
                    case "key_press": {
                        ExecuteKeyPress(parts[2]);
                        break;
                    }
                    case "media": {
                        ExecuteMedia(parts[2]);
                        break;
                    }
                    case "power": {
                        ExecutePower(parts[2]);
                        break;
                    }
                    default:
                        throw new ArgumentException("Unsupported action: " + action);
                }
                Console.Out.WriteLine("OK\\t" + seq);
                Console.Out.Flush();
            } catch (Exception ex) {
                Console.Out.WriteLine("ERR\\t" + seq + "\\t" + SanitizeErrorMessage(ex.Message));
                Console.Out.Flush();
            }
        }
    }
}
'@

[LinkFlowWin32Input]::RunLoop()
`.trim();
}

function formatRatioForWorker(ratio: number): string {
  if (!Number.isFinite(ratio)) return '0';
  const clamped = Math.max(0, Math.min(1, ratio));
  return Number(clamped.toFixed(6)).toString();
}

function formatIntForWorker(value: number): string {
  if (!Number.isFinite(value)) return '0';
  return String(Math.round(value));
}

/**
 * RemoteInputCommand を常駐 C# ワーカー向けのタブ区切り 1 行形式にエンコードする。
 */
export function encodeWorkerCommand(seq: number, command: RemoteInputCommand): string {
  switch (command.action) {
    case 'mouse_move':
      return `${seq}\tmouse_move\t${formatIntForWorker(command.dx)}\t${formatIntForWorker(command.dy)}`;
    case 'mouse_click':
      return `${seq}\tmouse_click\t${command.button}\t${command.doubleClick ? '1' : '0'}`;
    case 'mouse_button':
      return `${seq}\tmouse_button\t${command.button}\t${command.down ? '1' : '0'}`;
    case 'mouse_scroll':
      return `${seq}\tmouse_scroll\t${formatIntForWorker(command.dx)}\t${formatIntForWorker(command.dy)}`;
    case 'mouse_abs_move':
      return `${seq}\tmouse_abs_move\t${formatRatioForWorker(command.xRatio)}\t${formatRatioForWorker(command.yRatio)}`;
    case 'mouse_abs_click':
      return `${seq}\tmouse_abs_click\t${formatRatioForWorker(command.xRatio)}\t${formatRatioForWorker(command.yRatio)}\t${command.button}\t${command.doubleClick ? '1' : '0'}`;
    case 'mouse_drag':
      return `${seq}\tmouse_drag\t${formatRatioForWorker(command.startXRatio)}\t${formatRatioForWorker(command.startYRatio)}\t${formatRatioForWorker(command.endXRatio)}\t${formatRatioForWorker(command.endYRatio)}`;
    case 'text_input': {
      const b64 = Buffer.from(command.text, 'utf8').toString('base64');
      return `${seq}\ttext_input\t${b64}`;
    }
    case 'key_press':
      return `${seq}\tkey_press\t${command.key}`;
    case 'media':
      return `${seq}\tmedia\t${command.command}`;
    case 'power':
      return `${seq}\tpower\t${command.command}`;
    case 'laser_start':
    case 'laser_move':
    case 'laser_stop':
      // レーザーポインターは main.ts 側の重ね窓で処理する。PowerShell ワーカーには流さない
      throw new Error(`worker 非対応の操作です: ${command.action}`);
  }
}

function defaultSpawnRemoteWorker(): RemoteWorkerProcessLike {
  const scriptPath = path.join(
    os.tmpdir(),
    `linkflow-remote-input-${process.pid}-${Date.now()}.ps1`
  );
  // Windows PowerShell 5.1 で UTF-8 として確実に解釈されるよう BOM 付きで書き出す
  fs.writeFileSync(scriptPath, `\uFEFF${buildPowerShellWorkerScript()}`, 'utf8');

  const cleanupScriptFile = () => {
    try {
      if (fs.existsSync(scriptPath)) {
        fs.unlinkSync(scriptPath);
      }
    } catch {
      // ignore cleanup failure
    }
  };

  const child = spawn(
    'powershell.exe',
    ['-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-File', scriptPath],
    {
      windowsHide: true,
      stdio: ['pipe', 'pipe', 'pipe']
    }
  ) as unknown as ChildProcessWithoutNullStreams;

  child.once('exit', cleanupScriptFile);
  child.once('error', cleanupScriptFile);

  return child;
}

interface QueuedCommand {
  command: RemoteInputCommand;
  waiters: Array<{
    resolve: () => void;
    reject: (err: Error) => void;
  }>;
}

interface InFlightRequest {
  resolve: () => void;
  reject: (err: Error) => void;
  timer: NodeJS.Timeout;
}

const DEFAULT_REMOTE_WORKER_IDLE_MS = 3 * 60 * 1000;

/**
 * 遅延／事前起動対応の常駐 PowerShell + C# Win32 入力ワーカー。
 * 一時 .ps1 経由で起動し（ENAMETOOLONG 回避）、マウス移動・スクロールをコアレッシングして低遅延実行する。
 * 無操作時はアイドルタイマーでワーカーを自動終了し、次の入力時に透過的に再起動する。
 */
export class PowerShellRemoteInputRunner implements RemoteInputRunner {
  private readonly platform: NodeJS.Platform;
  private readonly spawnRunner: SpawnRemoteWorkerRunner;
  private readonly startupTimeoutMs: number;
  private readonly commandTimeoutMs: number;
  private readonly idleTimeoutMs: number;

  private child: RemoteWorkerProcessLike | null = null;
  private rl: readline.Interface | null = null;
  private readyPromise: Promise<void> | null = null;
  private resolveReady: (() => void) | null = null;
  private rejectReady: ((err: Error) => void) | null = null;
  private readySettled = false;

  private seq = 0;
  private inFlight = new Map<number, InFlightRequest>();
  private queued: QueuedCommand[] = [];
  private processing = false;
  private closed = false;
  private stderrTail = '';
  private idleTimer: NodeJS.Timeout | null = null;

  constructor(options: PowerShellRemoteInputRunnerOptions = {}) {
    this.platform = options.platform ?? process.platform;
    this.spawnRunner = options.spawnRunner ?? defaultSpawnRemoteWorker;
    this.startupTimeoutMs = options.startupTimeoutMs ?? 15000;
    this.commandTimeoutMs = options.commandTimeoutMs ?? 5000;
    this.idleTimeoutMs = options.idleTimeoutMs ?? DEFAULT_REMOTE_WORKER_IDLE_MS;
  }

  private clearIdleTimer(): void {
    if (this.idleTimer) {
      clearTimeout(this.idleTimer);
      this.idleTimer = null;
    }
  }

  private scheduleIdleShutdown(): void {
    this.clearIdleTimer();
    if (this.closed || this.idleTimeoutMs <= 0) return;
    if (!this.child || this.queued.length > 0 || this.inFlight.size > 0) return;
    this.idleTimer = setTimeout(() => {
      this.idleTimer = null;
      void this.shutdownWorkerOnly();
    }, this.idleTimeoutMs);
  }

  private async shutdownWorkerOnly(): Promise<void> {
    if (this.closed || !this.child || this.queued.length > 0 || this.inFlight.size > 0) {
      return;
    }
    const child = this.child;
    const exitSeq = ++this.seq;
    try {
      if (child.stdin.writable) {
        child.stdin.write(`${exitSeq}\t__exit__\n`, 'utf8');
        child.stdin.end();
      }
    } catch {
      // 終了時の書き込み失敗は無視
    }
    await new Promise<void>((resolve) => {
      const killTimer = setTimeout(() => {
        try {
          child.kill();
        } catch {
          // ignore
        }
        resolve();
      }, 1000);
      child.once('exit', () => {
        clearTimeout(killTimer);
        resolve();
      });
    });
    if (this.child === child) {
      this.cleanupWorker(new Error('リモート入力ワーカーは待機終了しました。'));
    }
  }

  private appendStderr(chunk: string): void {
    this.stderrTail = `${this.stderrTail}${chunk}`.slice(-2048);
  }

  private cleanupWorker(reasonError: Error): void {
    this.clearIdleTimer();
    const rejectReady = this.rejectReady;
    this.resolveReady = null;
    this.rejectReady = null;
    this.readyPromise = null;
    this.readySettled = false;
    if (rejectReady) {
      rejectReady(reasonError);
    }

    for (const [seq, req] of this.inFlight.entries()) {
      clearTimeout(req.timer);
      req.reject(reasonError);
      this.inFlight.delete(seq);
    }

    this.rl?.close();
    this.rl = null;
    this.child = null;
  }

  private ensureReady(): Promise<void> {
    this.clearIdleTimer();
    if (this.closed) {
      return Promise.reject(new Error('リモート入力ワーカーは既に終了しています。'));
    }
    if (this.platform !== 'win32') {
      return Promise.reject(new Error('Win32 リモート入力は Windows 環境でのみ実行できます。'));
    }
    if (this.readyPromise && this.child && !this.child.killed) {
      return this.readyPromise;
    }

    this.stderrTail = '';
    this.readySettled = false;
    const child = this.spawnRunner();
    const rl = readline.createInterface({ input: child.stdout });

    child.stderr?.on('data', (chunk: Buffer | string) => {
      const text = typeof chunk === 'string' ? chunk : chunk.toString('utf8');
      this.appendStderr(text);
    });

    const readyPromise = new Promise<void>((resolve, reject) => {
      const startupTimer = setTimeout(() => {
        if (!this.readySettled) {
          this.readySettled = true;
          const tail = this.stderrTail.trim();
          const err = new Error(
            tail
              ? `PowerShell 入力ワーカーの起動がタイムアウトしました: ${tail}`
              : 'PowerShell 入力ワーカーの起動がタイムアウトしました。'
          );
          try {
            child.kill();
          } catch {
            // ignore
          }
          this.cleanupWorker(err);
          reject(err);
        }
      }, this.startupTimeoutMs);

      this.resolveReady = () => {
        if (this.readySettled) return;
        this.readySettled = true;
        clearTimeout(startupTimer);
        this.resolveReady = null;
        this.rejectReady = null;
        resolve();
      };

      this.rejectReady = (err: Error) => {
        if (this.readySettled) return;
        this.readySettled = true;
        clearTimeout(startupTimer);
        this.resolveReady = null;
        this.rejectReady = null;
        reject(err);
      };
    });

    rl.on('line', (line) => {
      this.handleStdoutLine(line);
    });

    child.on('exit', (code, signal) => {
      const tail = this.stderrTail.trim();
      const suffix = tail ? ` (${tail})` : '';
      const err = new Error(
        `PowerShell 入力ワーカーが終了しました (code=${String(code)}, signal=${String(signal)})${suffix}`
      );
      this.cleanupWorker(err);
    });

    child.on('error', (err) => {
      const tail = this.stderrTail.trim();
      const wrapped = tail ? new Error(`${err.message} (${tail})`) : err;
      this.cleanupWorker(wrapped);
    });

    this.child = child;
    this.rl = rl;
    this.readyPromise = readyPromise;
    return readyPromise;
  }

  private handleStdoutLine(rawLine: string): void {
    const line = rawLine.trim();
    if (!line) return;

    if (line === 'READY') {
      this.resolveReady?.();
      return;
    }

    const firstTab = line.indexOf('\t');
    if (firstTab < 0) return;

    const status = line.slice(0, firstTab);
    const rest = line.slice(firstTab + 1);

    if (status === 'OK') {
      const seqNum = Number.parseInt(rest, 10);
      if (!Number.isInteger(seqNum)) return;
      const pending = this.inFlight.get(seqNum);
      if (pending) {
        clearTimeout(pending.timer);
        this.inFlight.delete(seqNum);
        pending.resolve();
      }
      return;
    }

    if (status === 'ERR') {
      const secondTab = rest.indexOf('\t');
      const seqStr = secondTab >= 0 ? rest.slice(0, secondTab) : rest;
      const msg = secondTab >= 0 ? rest.slice(secondTab + 1) : 'Win32 入力の実行に失敗しました。';
      const seqNum = Number.parseInt(seqStr, 10);
      if (!Number.isInteger(seqNum)) return;
      const pending = this.inFlight.get(seqNum);
      if (pending) {
        clearTimeout(pending.timer);
        this.inFlight.delete(seqNum);
        pending.reject(new Error(msg || 'Win32 入力の実行に失敗しました。'));
      }
    }
  }

  private tryCoalesceTail(command: RemoteInputCommand, waiter: { resolve: () => void; reject: (err: Error) => void }): boolean {
    if (this.queued.length === 0) return false;
    const tail = this.queued[this.queued.length - 1];

    if (tail.command.action === 'mouse_move' && command.action === 'mouse_move') {
      tail.command = {
        ...tail.command,
        dx: tail.command.dx + command.dx,
        dy: tail.command.dy + command.dy
      };
      tail.waiters.push(waiter);
      return true;
    }

    if (tail.command.action === 'mouse_scroll' && command.action === 'mouse_scroll') {
      tail.command = {
        ...tail.command,
        dx: tail.command.dx + command.dx,
        dy: tail.command.dy + command.dy
      };
      tail.waiters.push(waiter);
      return true;
    }

    if (tail.command.action === 'mouse_abs_move' && command.action === 'mouse_abs_move') {
      tail.command = command;
      tail.waiters.push(waiter);
      return true;
    }

    return false;
  }

  private async sendSingleCommand(command: RemoteInputCommand): Promise<void> {
    await this.ensureReady();
    const child = this.child;
    if (!child || !child.stdin.writable) {
      throw new Error('PowerShell 入力ワーカーの標準入力が利用できません。');
    }

    const seq = ++this.seq;
    const wireLine = encodeWorkerCommand(seq, command);

    await new Promise<void>((resolve, reject) => {
      const timer = setTimeout(() => {
        if (this.inFlight.delete(seq)) {
          reject(new Error('PowerShell 入力ワーカーの応答がタイムアウトしました。'));
        }
      }, this.commandTimeoutMs);

      this.inFlight.set(seq, { resolve, reject, timer });
      try {
        child.stdin.write(`${wireLine}\n`, 'utf8');
      } catch (err) {
        clearTimeout(timer);
        this.inFlight.delete(seq);
        reject(err instanceof Error ? err : new Error(String(err)));
      }
    });
  }

  private async drainQueue(): Promise<void> {
    if (this.processing) return;
    this.processing = true;
    this.clearIdleTimer();
    try {
      while (this.queued.length > 0) {
        const item = this.queued.shift()!;
        try {
          await this.sendSingleCommand(item.command);
          for (const w of item.waiters) {
            w.resolve();
          }
        } catch (err) {
          const error = err instanceof Error ? err : new Error(String(err));
          for (const w of item.waiters) {
            w.reject(error);
          }
        }
      }
    } finally {
      this.processing = false;
      if (this.queued.length > 0) {
        void this.drainQueue();
      } else if (this.inFlight.size === 0) {
        this.scheduleIdleShutdown();
      }
    }
  }

  async warmup(): Promise<void> {
    await this.ensureReady();
    this.scheduleIdleShutdown();
  }

  execute(command: RemoteInputCommand): Promise<void> {
    if (this.closed) {
      return Promise.reject(new Error('リモート入力ワーカーは既に終了しています。'));
    }
    this.clearIdleTimer();

    return new Promise<void>((resolve, reject) => {
      const waiter = { resolve, reject };
      if (!this.tryCoalesceTail(command, waiter)) {
        this.queued.push({ command, waiters: [waiter] });
      }
      void this.drainQueue();
    });
  }

  async shutdown(): Promise<void> {
    this.closed = true;
    this.clearIdleTimer();
    const pendingQueued = this.queued.splice(0, this.queued.length);
    if (pendingQueued.length > 0) {
      const err = new Error('リモート入力ワーカーは終了しました。');
      for (const item of pendingQueued) {
        for (const w of item.waiters) {
          w.reject(err);
        }
      }
    }

    const child = this.child;
    if (!child) return;

    const exitSeq = ++this.seq;
    try {
      if (child.stdin.writable) {
        child.stdin.write(`${exitSeq}\t__exit__\n`, 'utf8');
        child.stdin.end();
      }
    } catch {
      // 終了時の書き込み失敗は無視
    }

    await new Promise<void>((resolve) => {
      const killTimer = setTimeout(() => {
        try {
          child.kill();
        } catch {
          // ignore
        }
        resolve();
      }, 1000);

      child.once('exit', () => {
        clearTimeout(killTimer);
        resolve();
      });
    });

    this.cleanupWorker(new Error('リモート入力ワーカーは終了しました。'));
  }
}

export interface RemoteControlManagerOptions {
  getSettings: () => AppSettings;
  runner?: RemoteInputRunner;
}

/**
 * スマホからのリモコン入力検証・権限制御・実行を統括するマネージャ。
 */
export class RemoteControlManager {
  private readonly getSettings: () => AppSettings;
  private readonly runner: RemoteInputRunner;

  constructor(options: RemoteControlManagerOptions) {
    this.getSettings = options.getSettings;
    this.runner = options.runner ?? new PowerShellRemoteInputRunner();
  }

  async warmup(): Promise<void> {
    if (this.runner.warmup) {
      await this.runner.warmup();
    }
  }

  async execute(payload: unknown): Promise<RemoteInputCommand> {
    if (!isValidRemoteInput(payload)) {
      throw new InvalidRemoteInputError();
    }

    if (
      payload.action === 'laser_start' ||
      payload.action === 'laser_move' ||
      payload.action === 'laser_stop'
    ) {
      // ワーカーには流さない（呼び出し側の取り違え防止）
      throw new InvalidRemoteInputError();
    }

    if (payload.action === 'power' && !this.getSettings().allowRemotePowerControl) {
      throw new RemotePowerControlDisabledError();
    }

    await this.runner.execute(payload);
    return payload;
  }

  async shutdown(): Promise<void> {
    await this.runner.shutdown();
  }
}
