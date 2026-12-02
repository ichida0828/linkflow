import { spawn, type ChildProcessWithoutNullStreams } from 'node:child_process';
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
}

/**
 * 常駐 PowerShell Win32 入力ワーカー用のスクリプトを生成する。
 * stdin から 1 行 JSON を受け取り、user32.dll / powrprof.dll で入力を実行する。
 */
export function buildPowerShellWorkerScript(): string {
  return `
$ErrorActionPreference = 'Stop'
[Console]::InputEncoding = [System.Text.Encoding]::UTF8
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8

Add-Type -TypeDefinition @"
using System;
using System.Runtime.InteropServices;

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

    public static void MoveMouseRelative(int dx, int dy) {
        POINT pt;
        if (GetCursorPos(out pt)) {
            SetCursorPos(pt.X + dx, pt.Y + dy);
        }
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
                    mi = new MOUSEINPUT { dx = nx, dy = ny, dwFlags = MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE }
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
            System.Threading.Thread.Sleep(8);
        }

        INPUT[] upInput = new INPUT[] {
            new INPUT { type = INPUT_MOUSE, u = new INPUTUNION { mi = new MOUSEINPUT { dwFlags = MOUSEEVENTF_LEFTUP } } }
        };
        SendInput(1, upInput, Marshal.SizeOf(typeof(INPUT)));
    }

    public static void ClickMouse(string button, bool doubleClick) {
        uint downFlag = MOUSEEVENTF_LEFTDOWN;
        uint upFlag = MOUSEEVENTF_LEFTUP;
        if (button == "right") {
            downFlag = MOUSEEVENTF_RIGHTDOWN;
            upFlag = MOUSEEVENTF_RIGHTUP;
        } else if (button == "middle") {
            downFlag = MOUSEEVENTF_MIDDLEDOWN;
            upFlag = MOUSEEVENTF_MIDDLEUP;
        }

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

    public static void SendUnicodeText(string text) {
        if (string.IsNullOrEmpty(text)) return;
        var list = new System.Collections.Generic.List<INPUT>(text.Length * 2);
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
}
"@

while ($true) {
    $line = [Console]::In.ReadLine()
    if ($null -eq $line) { break }
    if ([string]::IsNullOrWhiteSpace($line)) { continue }
    try {
        $cmd = $line | ConvertFrom-Json
        if ($cmd.action -eq '__exit__') {
            [Console]::Out.WriteLine('{"ok":true}')
            [Console]::Out.Flush()
            break
        }
        switch ($cmd.action) {
            'mouse_move' {
                [LinkFlowWin32Input]::MoveMouseRelative([int][Math]::Round([double]$cmd.dx), [int][Math]::Round([double]$cmd.dy))
            }
            'mouse_click' {
                $dbl = $false
                if ($null -ne $cmd.doubleClick) { $dbl = [bool]$cmd.doubleClick }
                [LinkFlowWin32Input]::ClickMouse([string]$cmd.button, $dbl)
            }
            'mouse_scroll' {
                [LinkFlowWin32Input]::ScrollMouse([int][Math]::Round([double]$cmd.dx), [int][Math]::Round([double]$cmd.dy))
            }
            'mouse_abs_move' {
                [LinkFlowWin32Input]::MoveMouseAbsolute([double]$cmd.xRatio, [double]$cmd.yRatio)
            }
            'mouse_abs_click' {
                $dbl = $false
                if ($null -ne $cmd.doubleClick) { $dbl = [bool]$cmd.doubleClick }
                [LinkFlowWin32Input]::ClickMouseAbsolute([double]$cmd.xRatio, [double]$cmd.yRatio, [string]$cmd.button, $dbl)
            }
            'mouse_drag' {
                [LinkFlowWin32Input]::DragMouseAbsolute([double]$cmd.startXRatio, [double]$cmd.startYRatio, [double]$cmd.endXRatio, [double]$cmd.endYRatio)
            }
            'text_input' {
                [LinkFlowWin32Input]::SendUnicodeText([string]$cmd.text)
            }
            'key_press' {
                switch ([string]$cmd.key) {
                    'enter' { [LinkFlowWin32Input]::SendSingleKey(0x0D, $false) }
                    'backspace' { [LinkFlowWin32Input]::SendSingleKey(0x08, $false) }
                    'tab' { [LinkFlowWin32Input]::SendSingleKey(0x09, $false) }
                    'escape' { [LinkFlowWin32Input]::SendSingleKey(0x1B, $false) }
                    'up' { [LinkFlowWin32Input]::SendSingleKey(0x26, $true) }
                    'down' { [LinkFlowWin32Input]::SendSingleKey(0x28, $true) }
                    'left' { [LinkFlowWin32Input]::SendSingleKey(0x25, $true) }
                    'right' { [LinkFlowWin32Input]::SendSingleKey(0x27, $true) }
                    'space' { [LinkFlowWin32Input]::SendSingleKey(0x20, $false) }
                    'copy' { [LinkFlowWin32Input]::SendCombo(0x11, 0x43, $false) }
                    'paste' { [LinkFlowWin32Input]::SendCombo(0x11, 0x56, $false) }
                    'undo' { [LinkFlowWin32Input]::SendCombo(0x11, 0x5A, $false) }
                    'select_all' { [LinkFlowWin32Input]::SendCombo(0x11, 0x41, $false) }
                    'alt_tab' { [LinkFlowWin32Input]::SendCombo(0x12, 0x09, $false) }
                    'win_d' { [LinkFlowWin32Input]::SendCombo(0x5B, 0x44, $true) }
                    default { throw "Unsupported key: $($cmd.key)" }
                }
            }
            'media' {
                switch ([string]$cmd.command) {
                    'play_pause' { [LinkFlowWin32Input]::SendSingleKey(0xB3, $false) }
                    'next' { [LinkFlowWin32Input]::SendSingleKey(0xB0, $false) }
                    'prev' { [LinkFlowWin32Input]::SendSingleKey(0xB1, $false) }
                    'vol_up' { [LinkFlowWin32Input]::SendSingleKey(0xAF, $false) }
                    'vol_down' { [LinkFlowWin32Input]::SendSingleKey(0xAE, $false) }
                    'vol_mute' { [LinkFlowWin32Input]::SendSingleKey(0xAD, $false) }
                    default { throw "Unsupported media command: $($cmd.command)" }
                }
            }
            'power' {
                switch ([string]$cmd.command) {
                    'lock' { [void][LinkFlowWin32Input]::LockWorkStation() }
                    'sleep' { [void][LinkFlowWin32Input]::SetSuspendState($false, $false, $false) }
                    default { throw "Unsupported power command: $($cmd.command)" }
                }
            }
            default {
                throw "Unsupported action: $($cmd.action)"
            }
        }
        [Console]::Out.WriteLine('{"ok":true}')
        [Console]::Out.Flush()
    } catch {
        $errJson = @{ ok = $false; error = $_.Exception.Message } | ConvertTo-Json -Compress
        [Console]::Out.WriteLine($errJson)
        [Console]::Out.Flush()
    }
}
`.trim();
}

/**
 * 遅延起動の常駐 PowerShell Win32 入力ワーカー。
 */
export class PowerShellRemoteInputRunner implements RemoteInputRunner {
  private child: ChildProcessWithoutNullStreams | null = null;
  private rl: readline.Interface | null = null;
  private queue: Promise<void> = Promise.resolve();
  private pendingResolve: ((line: string) => void) | null = null;
  private pendingReject: ((err: Error) => void) | null = null;
  private closed = false;

  private ensureWorker(): void {
    if (this.closed) {
      throw new Error('リモート入力ワーカーは既に終了しています。');
    }
    if (this.child && !this.child.killed) {
      return;
    }
    if (process.platform !== 'win32') {
      throw new Error('Win32 リモート入力は Windows 環境でのみ実行できます。');
    }

    const encodedScript = Buffer.from(buildPowerShellWorkerScript(), 'utf16le').toString('base64');
    const child = spawn(
      'powershell.exe',
      ['-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-EncodedCommand', encodedScript],
      {
        windowsHide: true,
        stdio: ['pipe', 'pipe', 'pipe']
      }
    );

    const rl = readline.createInterface({ input: child.stdout });
    rl.on('line', (line) => {
      const resolve = this.pendingResolve;
      this.pendingResolve = null;
      this.pendingReject = null;
      if (resolve) {
        resolve(line);
      }
    });

    child.on('exit', () => {
      const reject = this.pendingReject;
      this.pendingResolve = null;
      this.pendingReject = null;
      this.child = null;
      this.rl?.close();
      this.rl = null;
      if (reject) {
        reject(new Error('PowerShell 入力ワーカーが終了しました。'));
      }
    });

    child.on('error', (err) => {
      const reject = this.pendingReject;
      this.pendingResolve = null;
      this.pendingReject = null;
      if (reject) {
        reject(err);
      }
    });

    this.child = child;
    this.rl = rl;
  }

  execute(command: RemoteInputCommand): Promise<void> {
    const run = async () => {
      this.ensureWorker();
      const child = this.child;
      if (!child || !child.stdin.writable) {
        throw new Error('PowerShell 入力ワーカーの標準入力が利用できません。');
      }

      const responseLine = await new Promise<string>((resolve, reject) => {
        const timer = setTimeout(() => {
          this.pendingResolve = null;
          this.pendingReject = null;
          reject(new Error('PowerShell 入力ワーカーの応答がタイムアウトしました。'));
        }, 10000);

        this.pendingResolve = (line) => {
          clearTimeout(timer);
          resolve(line);
        };
        this.pendingReject = (err) => {
          clearTimeout(timer);
          reject(err);
        };

        child.stdin.write(`${JSON.stringify(command)}\n`, 'utf8');
      });

      const parsed = JSON.parse(responseLine) as { ok?: boolean; error?: string };
      if (!parsed.ok) {
        throw new Error(parsed.error || 'Win32 入力の実行に失敗しました。');
      }
    };

    const next = this.queue.then(run, run);
    this.queue = next.catch(() => undefined);
    return next;
  }

  async shutdown(): Promise<void> {
    this.closed = true;
    const child = this.child;
    if (!child) return;

    try {
      if (child.stdin.writable) {
        child.stdin.write(`${JSON.stringify({ action: '__exit__' })}\n`, 'utf8');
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

    this.rl?.close();
    this.rl = null;
    this.child = null;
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

  async execute(payload: unknown): Promise<RemoteInputCommand> {
    if (!isValidRemoteInput(payload)) {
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
