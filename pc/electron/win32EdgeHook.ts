import { spawn, type ChildProcessWithoutNullStreams } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import readline from 'node:readline';
import type { SeamlessCursorSide, SeamlessCursorTriggerMode } from './protocol';
import type { UhidMouseButton } from './scrcpyUhidClient';

export interface Win32EdgeHookConfig {
  enabled: boolean;
  side: SeamlessCursorSide;
  triggerMode: SeamlessCursorTriggerMode;
  dwellMs: number;
}

export type Win32HookEvent =
  | {
      event: 'ready';
    }
  | {
      event: 'edge_enter' | 'captured';
      yRatio: number;
      anchorX: number;
      anchorY: number;
      vLeft: number;
      vTop: number;
      vWidth: number;
      vHeight: number;
    }
  | {
      event: 'move';
      dx: number;
      dy: number;
    }
  | {
      event: 'mouse_button';
      button: UhidMouseButton;
      down: boolean;
    }
  | {
      event: 'mouse_wheel';
      v: number;
      h: number;
    }
  | {
      event: 'key';
      vk: number;
      scan: number;
      ext: boolean;
      down: boolean;
    }
  | {
      event: 'escape' | 'hotkey_release' | 'released';
    }
  | {
      event: 'error';
      message: string;
    };

export interface EdgeHookChildProcessLike {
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

export type SpawnEdgeHookRunner = () => EdgeHookChildProcessLike;

/**
 * Windows 低レベルマウス/キーボードフック (WH_MOUSE_LL / WH_KEYBOARD_LL) 用の
 * 常駐 PowerShell + C# スクリプトを生成する。
 *
 * 設計上の安全策:
 * - フックコールバック内では一切同期 I/O を行わず BlockingCollection 経由で非同期出力する。
 * - SetSystemCursor は使わないため異常終了時も Windows カーソルは消えない。
 * - Esc / Ctrl+Alt+Right / stdin EOF で必ず即座にフック解除・PC 操作復帰する。
 */
export function buildWin32EdgeHookScript(): string {
  return `
$ErrorActionPreference = 'Stop'
[Console]::InputEncoding = [System.Text.Encoding]::UTF8
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8

Add-Type -TypeDefinition @'
using System;
using System.Collections.Concurrent;
using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Threading;

public static class LinkFlowEdgeHook {
    [StructLayout(LayoutKind.Sequential)]
    public struct POINT {
        public int X;
        public int Y;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct RECT {
        public int Left;
        public int Top;
        public int Right;
        public int Bottom;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct MONITORINFO {
        public int cbSize;
        public RECT rcMonitor;
        public RECT rcWork;
        public uint dwFlags;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct MSLLHOOKSTRUCT {
        public POINT pt;
        public uint mouseData;
        public uint flags;
        public uint time;
        public IntPtr dwExtraInfo;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct KBDLLHOOKSTRUCT {
        public uint vkCode;
        public uint scanCode;
        public uint flags;
        public uint time;
        public IntPtr dwExtraInfo;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct MSG {
        public IntPtr hwnd;
        public uint message;
        public IntPtr wParam;
        public IntPtr lParam;
        public uint time;
        public POINT pt;
    }

    public delegate IntPtr LowLevelProc(int nCode, IntPtr wParam, IntPtr lParam);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern IntPtr SetWindowsHookEx(int idHook, LowLevelProc lpfn, IntPtr hMod, uint dwThreadId);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool UnhookWindowsHookEx(IntPtr hhk);

    [DllImport("user32.dll")]
    private static extern IntPtr CallNextHookEx(IntPtr hhk, int nCode, IntPtr wParam, IntPtr lParam);

    [DllImport("user32.dll")]
    private static extern int GetMessage(out MSG lpMsg, IntPtr hWnd, uint wMsgFilterMin, uint wMsgFilterMax);

    [DllImport("user32.dll")]
    private static extern bool TranslateMessage(ref MSG lpMsg);

    [DllImport("user32.dll")]
    private static extern IntPtr DispatchMessage(ref MSG lpMsg);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool PostThreadMessage(uint idThread, uint Msg, IntPtr wParam, IntPtr lParam);

    [DllImport("kernel32.dll")]
    private static extern uint GetCurrentThreadId();

    [DllImport("kernel32.dll", CharSet = CharSet.Auto, SetLastError = true)]
    private static extern IntPtr GetModuleHandle(string lpModuleName);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool GetCursorPos(out POINT lpPoint);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool SetCursorPos(int X, int Y);

    [DllImport("user32.dll")]
    private static extern int GetSystemMetrics(int nIndex);

    [DllImport("user32.dll")]
    private static extern IntPtr MonitorFromPoint(POINT pt, uint dwFlags);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool GetMonitorInfo(IntPtr hMonitor, ref MONITORINFO lpmi);

    [DllImport("user32.dll")]
    private static extern short GetAsyncKeyState(int vKey);

    [DllImport("user32.dll")]
    private static extern bool SetProcessDpiAwarenessContext(IntPtr value);

    private const int WH_KEYBOARD_LL = 13;
    private const int WH_MOUSE_LL = 14;
    private const uint WM_QUIT = 0x0012;
    private const uint MONITOR_DEFAULTTONEAREST = 2;

    private const int WM_MOUSEMOVE = 0x0200;
    private const int WM_LBUTTONDOWN = 0x0201;
    private const int WM_LBUTTONUP = 0x0202;
    private const int WM_RBUTTONDOWN = 0x0204;
    private const int WM_RBUTTONUP = 0x0205;
    private const int WM_MBUTTONDOWN = 0x0207;
    private const int WM_MBUTTONUP = 0x0208;
    private const int WM_MOUSEWHEEL = 0x020A;
    private const int WM_XBUTTONDOWN = 0x020B;
    private const int WM_XBUTTONUP = 0x020C;
    private const int WM_MOUSEHWHEEL = 0x020E;

    private const int WM_KEYDOWN = 0x0100;
    private const int WM_KEYUP = 0x0101;
    private const int WM_SYSKEYDOWN = 0x0104;
    private const int WM_SYSKEYUP = 0x0105;

    private const uint LLMHF_INJECTED = 0x00000001;
    private const uint LLKHF_EXTENDED = 0x00000001;
    private const uint LLKHF_INJECTED = 0x00000010;

    private const int SM_XVIRTUALSCREEN = 76;
    private const int SM_YVIRTUALSCREEN = 77;
    private const int SM_CXVIRTUALSCREEN = 78;
    private const int SM_CYVIRTUALSCREEN = 79;

    private static readonly BlockingCollection<string> _outQueue = new BlockingCollection<string>(4096);
    private static volatile bool _enabled = false;
    private static volatile string _side = "right";
    private static volatile string _triggerMode = "edge_instant";
    private static volatile int _dwellMs = 400;

    private static volatile bool _captured = false;
    private static int _anchorX = 0;
    private static int _anchorY = 0;
    private static int _lastReturnX = 0;
    private static int _lastReturnY = 0;
    private static int _releasedAtTick = unchecked(Environment.TickCount - 10000);
    private static long _edgeEnterTicks = 0;
    private static int _edgeHitCount = 0;
    private static int _vLeft = 0;
    private static int _vTop = 0;
    private static int _vWidth = 1920;
    private static int _vHeight = 1080;
    private static int _vMetricsAtTick = unchecked(Environment.TickCount - 10000);
    private static uint _hookThreadId = 0;
    private static IntPtr _mouseHook = IntPtr.Zero;
    private static IntPtr _keyboardHook = IntPtr.Zero;
    private static LowLevelProc _mouseDelegate;
    private static LowLevelProc _keyboardDelegate;

    public static void InitDpi() {
        try {
            // DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2 = -4
            SetProcessDpiAwarenessContext(new IntPtr(-4));
        } catch {
            // Ignore on older OS versions
        }
    }

    public static void Configure(bool enabled, string side, string triggerMode, int dwellMs) {
        _enabled = enabled;
        _side = (side == "left") ? "left" : "right";
        if (triggerMode == "edge_dwell" || triggerMode == "hotkey_only" || triggerMode == "edge_instant") {
            _triggerMode = triggerMode;
        } else {
            _triggerMode = "edge_instant";
        }
        _dwellMs = Math.Max(50, Math.Min(3000, dwellMs));
        _edgeEnterTicks = 0;
        _edgeHitCount = 0;
        RefreshVirtualScreenBounds();
    }

    public static void CaptureNow() {
        POINT pt;
        if (!GetCursorPos(out pt)) {
            pt = new POINT { X = 100, Y = 100 };
        }
        EnterCaptured(pt, "captured");
    }

    public static void ReleaseToPoint(int x, int y) {
        _captured = false;
        _edgeEnterTicks = 0;
        _edgeHitCount = 0;
        _releasedAtTick = Environment.TickCount;
        SetCursorPos(x, y);
        Enqueue("{\\"event\\":\\"released\\"}");
    }

    public static void StopLoop() {
        _captured = false;
        _outQueue.CompleteAdding();
        if (_hookThreadId != 0) {
            PostThreadMessage(_hookThreadId, WM_QUIT, IntPtr.Zero, IntPtr.Zero);
        }
    }

    public static string TakeOutputLine() {
        return _outQueue.Take();
    }

    private static void Enqueue(string jsonLine) {
        _outQueue.TryAdd(jsonLine);
    }

    private static void RefreshVirtualScreenBounds() {
        _vLeft = GetSystemMetrics(SM_XVIRTUALSCREEN);
        _vTop = GetSystemMetrics(SM_YVIRTUALSCREEN);
        _vWidth = Math.Max(1, GetSystemMetrics(SM_CXVIRTUALSCREEN));
        _vHeight = Math.Max(1, GetSystemMetrics(SM_CYVIRTUALSCREEN));
        _vMetricsAtTick = Environment.TickCount;
    }

    private static void GetVirtualScreenBounds(out int vLeft, out int vTop, out int vWidth, out int vHeight) {
        if (unchecked(Environment.TickCount - _vMetricsAtTick) >= 2000) {
            RefreshVirtualScreenBounds();
        }
        vLeft = _vLeft;
        vTop = _vTop;
        vWidth = _vWidth;
        vHeight = _vHeight;
    }

    private static void ComputeAnchorForPoint(POINT pt, out int ax, out int ay) {
        IntPtr mon = MonitorFromPoint(pt, MONITOR_DEFAULTTONEAREST);
        MONITORINFO mi = new MONITORINFO();
        mi.cbSize = Marshal.SizeOf(typeof(MONITORINFO));
        if (mon != IntPtr.Zero && GetMonitorInfo(mon, ref mi)) {
            ax = (mi.rcMonitor.Left + mi.rcMonitor.Right) / 2;
            ay = (mi.rcMonitor.Top + mi.rcMonitor.Bottom) / 2;
            return;
        }
        int vLeft, vTop, vWidth, vHeight;
        GetVirtualScreenBounds(out vLeft, out vTop, out vWidth, out vHeight);
        ax = vLeft + vWidth / 2;
        ay = vTop + vHeight / 2;
    }

    private static void EnterCaptured(POINT pt, string eventName) {
        RefreshVirtualScreenBounds();
        int vLeft = _vLeft, vTop = _vTop, vWidth = _vWidth, vHeight = _vHeight;

        double yRatio = (double)(pt.Y - vTop) / Math.Max(1, vHeight - 1);
        if (yRatio < 0.0) yRatio = 0.0;
        if (yRatio > 1.0) yRatio = 1.0;

        _lastReturnX = (_side == "right") ? (vLeft + vWidth - 14) : (vLeft + 14);
        _lastReturnY = pt.Y;

        int ax, ay;
        ComputeAnchorForPoint(pt, out ax, out ay);
        _anchorX = ax;
        _anchorY = ay;
        _captured = true;
        _edgeEnterTicks = 0;
        _edgeHitCount = 0;

        SetCursorPos(_anchorX, _anchorY);

        string yStr = yRatio.ToString("0.####", System.Globalization.CultureInfo.InvariantCulture);
        Enqueue(string.Format(
            System.Globalization.CultureInfo.InvariantCulture,
            "{{\\"event\\":\\"{0}\\",\\"yRatio\\":{1},\\"anchorX\\":{2},\\"anchorY\\":{3},\\"vLeft\\":{4},\\"vTop\\":{5},\\"vWidth\\":{6},\\"vHeight\\":{7}}}",
            eventName, yStr, _anchorX, _anchorY, vLeft, vTop, vWidth, vHeight
        ));
    }

    private static IntPtr MouseHookProc(int nCode, IntPtr wParam, IntPtr lParam) {
        if (nCode >= 0) {
            int msg = wParam.ToInt32();
            if (!_captured) {
                if (msg != WM_MOUSEMOVE || !_enabled || _triggerMode == "hotkey_only") {
                    return CallNextHookEx(_mouseHook, nCode, wParam, lParam);
                }

                // 未キャプチャ時は Marshal.ReadInt32 でゼロアロケーション読み取りし、画面端到達時のみ GetAsyncKeyState を呼ぶ
                int flags = Marshal.ReadInt32(lParam, 12);
                if ((flags & LLMHF_INJECTED) != 0) {
                    return CallNextHookEx(_mouseHook, nCode, wParam, lParam);
                }

                if (unchecked(Environment.TickCount - _releasedAtTick) >= 500) {
                    int ptX = Marshal.ReadInt32(lParam, 0);
                    int ptY = Marshal.ReadInt32(lParam, 4);
                    int vLeft, vTop, vWidth, vHeight;
                    GetVirtualScreenBounds(out vLeft, out vTop, out vWidth, out vHeight);
                    bool inDeadCorner = (ptY <= vTop + 32) || (ptY >= vTop + vHeight - 48);
                    bool atEdge = !inDeadCorner && (
                        (_side == "right")
                            ? (ptX >= vLeft + vWidth - 2)
                            : (ptX <= vLeft + 1)
                    );

                    if (atEdge) {
                        if ((GetAsyncKeyState(0x01) & 0x8000) == 0) {
                            long nowMs = DateTime.UtcNow.Ticks / TimeSpan.TicksPerMillisecond;
                            if (_triggerMode == "edge_instant") {
                                _edgeHitCount++;
                                if (_edgeHitCount >= 1) {
                                    EnterCaptured(new POINT { X = ptX, Y = ptY }, "edge_enter");
                                    return new IntPtr(1);
                                }
                            } else {
                                if (_edgeEnterTicks == 0) {
                                    _edgeEnterTicks = nowMs;
                                } else if (nowMs - _edgeEnterTicks >= _dwellMs) {
                                    EnterCaptured(new POINT { X = ptX, Y = ptY }, "edge_enter");
                                    return new IntPtr(1);
                                }
                            }
                        } else {
                            _edgeEnterTicks = 0;
                            _edgeHitCount = 0;
                        }
                    } else {
                        _edgeEnterTicks = 0;
                        _edgeHitCount = 0;
                    }
                } else {
                    _edgeEnterTicks = 0;
                    _edgeHitCount = 0;
                }
                return CallNextHookEx(_mouseHook, nCode, wParam, lParam);
            }

            MSLLHOOKSTRUCT info = (MSLLHOOKSTRUCT)Marshal.PtrToStructure(lParam, typeof(MSLLHOOKSTRUCT));
            if ((info.flags & LLMHF_INJECTED) != 0) {
                return CallNextHookEx(_mouseHook, nCode, wParam, lParam);
            }

            // Captured: block PC input and stream relative delta to Android smartphone
            switch (msg) {
                case WM_MOUSEMOVE: {
                    int dx = info.pt.X - _anchorX;
                    int dy = info.pt.Y - _anchorY;
                    if (dx != 0 || dy != 0) {
                        Enqueue(string.Format(
                            System.Globalization.CultureInfo.InvariantCulture,
                            "{{\\"event\\":\\"move\\",\\"dx\\":{0},\\"dy\\":{1}}}",
                            dx, dy
                        ));
                    }
                    return new IntPtr(1);
                }
                case WM_LBUTTONDOWN:
                    Enqueue("{\\"event\\":\\"mouse_button\\",\\"button\\":\\"left\\",\\"down\\":true}");
                    return new IntPtr(1);
                case WM_LBUTTONUP:
                    Enqueue("{\\"event\\":\\"mouse_button\\",\\"button\\":\\"left\\",\\"down\\":false}");
                    return new IntPtr(1);
                case WM_RBUTTONDOWN:
                    Enqueue("{\\"event\\":\\"mouse_button\\",\\"button\\":\\"right\\",\\"down\\":true}");
                    return new IntPtr(1);
                case WM_RBUTTONUP:
                    Enqueue("{\\"event\\":\\"mouse_button\\",\\"button\\":\\"right\\",\\"down\\":false}");
                    return new IntPtr(1);
                case WM_MBUTTONDOWN:
                    Enqueue("{\\"event\\":\\"mouse_button\\",\\"button\\":\\"middle\\",\\"down\\":true}");
                    return new IntPtr(1);
                case WM_MBUTTONUP:
                    Enqueue("{\\"event\\":\\"mouse_button\\",\\"button\\":\\"middle\\",\\"down\\":false}");
                    return new IntPtr(1);
                case WM_XBUTTONDOWN: {
                    uint xBtn = (info.mouseData >> 16) & 0xFFFF;
                    string btnName = (xBtn == 2) ? "x2" : "x1";
                    Enqueue("{\\"event\\":\\"mouse_button\\",\\"button\\":\\"" + btnName + "\\",\\"down\\":true}");
                    return new IntPtr(1);
                }
                case WM_XBUTTONUP: {
                    uint xBtn = (info.mouseData >> 16) & 0xFFFF;
                    string btnName = (xBtn == 2) ? "x2" : "x1";
                    Enqueue("{\\"event\\":\\"mouse_button\\",\\"button\\":\\"" + btnName + "\\",\\"down\\":false}");
                    return new IntPtr(1);
                }
                case WM_MOUSEWHEEL: {
                    short delta = unchecked((short)((info.mouseData >> 16) & 0xFFFF));
                    Enqueue(string.Format(
                        System.Globalization.CultureInfo.InvariantCulture,
                        "{{\\"event\\":\\"mouse_wheel\\",\\"v\\":{0},\\"h\\":0}}",
                        delta
                    ));
                    return new IntPtr(1);
                }
                case WM_MOUSEHWHEEL: {
                    short delta = unchecked((short)((info.mouseData >> 16) & 0xFFFF));
                    Enqueue(string.Format(
                        System.Globalization.CultureInfo.InvariantCulture,
                        "{{\\"event\\":\\"mouse_wheel\\",\\"v\\":0,\\"h\\":{0}}}",
                        delta
                    ));
                    return new IntPtr(1);
                }
            }
        }
        return CallNextHookEx(_mouseHook, nCode, wParam, lParam);
    }

    private static IntPtr KeyboardHookProc(int nCode, IntPtr wParam, IntPtr lParam) {
        if (nCode >= 0 && _captured) {
            KBDLLHOOKSTRUCT info = (KBDLLHOOKSTRUCT)Marshal.PtrToStructure(lParam, typeof(KBDLLHOOKSTRUCT));
            if ((info.flags & LLKHF_INJECTED) != 0) {
                return CallNextHookEx(_keyboardHook, nCode, wParam, lParam);
            }
            int msg = wParam.ToInt32();
            bool isDown = (msg == WM_KEYDOWN || msg == WM_SYSKEYDOWN);
            bool isUp = (msg == WM_KEYUP || msg == WM_SYSKEYUP);
            if (!isDown && !isUp) {
                return CallNextHookEx(_keyboardHook, nCode, wParam, lParam);
            }

            // Failsafe: Esc releases immediately to PC
            if (isDown && info.vkCode == 0x1B) {
                _captured = false;
                _releasedAtTick = Environment.TickCount;
                SetCursorPos(_lastReturnX, _lastReturnY);
                Enqueue("{\\"event\\":\\"escape\\"}");
                return new IntPtr(1);
            }

            // Ctrl + Alt + Right also releases immediately to PC
            if (isDown && info.vkCode == 0x27) {
                bool ctrl = (GetAsyncKeyState(0x11) & 0x8000) != 0;
                bool alt = (GetAsyncKeyState(0x12) & 0x8000) != 0;
                if (ctrl && alt) {
                    _captured = false;
                    _releasedAtTick = Environment.TickCount;
                    SetCursorPos(_lastReturnX, _lastReturnY);
                    Enqueue("{\\"event\\":\\"hotkey_release\\"}");
                    return new IntPtr(1);
                }
            }

            bool isExt = (info.flags & LLKHF_EXTENDED) != 0;
            Enqueue(string.Format(
                System.Globalization.CultureInfo.InvariantCulture,
                "{{\\"event\\":\\"key\\",\\"vk\\":{0},\\"scan\\":{1},\\"ext\\":{2},\\"down\\":{3}}}",
                info.vkCode,
                info.scanCode,
                isExt ? "true" : "false",
                isDown ? "true" : "false"
            ));
            return new IntPtr(1);
        }
        return CallNextHookEx(_keyboardHook, nCode, wParam, lParam);
    }

    public static void RunMessageLoop() {
        _hookThreadId = GetCurrentThreadId();
        _mouseDelegate = new LowLevelProc(MouseHookProc);
        _keyboardDelegate = new LowLevelProc(KeyboardHookProc);

        IntPtr hMod = IntPtr.Zero;
        try {
            using (Process curProcess = Process.GetCurrentProcess())
            using (ProcessModule curModule = curProcess.MainModule) {
                if (curModule != null) {
                    hMod = GetModuleHandle(curModule.ModuleName);
                }
            }
        } catch {
            hMod = IntPtr.Zero;
        }

        _mouseHook = SetWindowsHookEx(WH_MOUSE_LL, _mouseDelegate, hMod, 0);
        _keyboardHook = SetWindowsHookEx(WH_KEYBOARD_LL, _keyboardDelegate, hMod, 0);

        if (_mouseHook == IntPtr.Zero || _keyboardHook == IntPtr.Zero) {
            int err = Marshal.GetLastWin32Error();
            if (_mouseHook != IntPtr.Zero) { UnhookWindowsHookEx(_mouseHook); _mouseHook = IntPtr.Zero; }
            if (_keyboardHook != IntPtr.Zero) { UnhookWindowsHookEx(_keyboardHook); _keyboardHook = IntPtr.Zero; }
            Enqueue("{\\"event\\":\\"error\\",\\"message\\":\\"SetWindowsHookEx failed: " + err + "\\"}");
            _outQueue.CompleteAdding();
            return;
        }

        Enqueue("{\\"event\\":\\"ready\\"}");

        try {
            MSG msg;
            while (GetMessage(out msg, IntPtr.Zero, 0, 0) > 0) {
                TranslateMessage(ref msg);
                DispatchMessage(ref msg);
            }
        } finally {
            if (_mouseHook != IntPtr.Zero) {
                UnhookWindowsHookEx(_mouseHook);
                _mouseHook = IntPtr.Zero;
            }
            if (_keyboardHook != IntPtr.Zero) {
                UnhookWindowsHookEx(_keyboardHook);
                _keyboardHook = IntPtr.Zero;
            }
        }
    }

    private static string ExtractJsonString(string json, string key) {
        var m = System.Text.RegularExpressions.Regex.Match(
            json,
            "\\"" + key + "\\"\\\\s*:\\\\s*\\"([^\\"]*)\\""
        );
        return m.Success ? m.Groups[1].Value : null;
    }

    private static int ExtractJsonInt(string json, string key, int fallback) {
        var m = System.Text.RegularExpressions.Regex.Match(
            json,
            "\\"" + key + "\\"\\\\s*:\\\\s*(-?\\\\d+)"
        );
        int val;
        return (m.Success && int.TryParse(m.Groups[1].Value, out val)) ? val : fallback;
    }

    private static bool ExtractJsonBool(string json, string key, bool fallback) {
        var m = System.Text.RegularExpressions.Regex.Match(
            json,
            "\\"" + key + "\\"\\\\s*:\\\\s*(true|false)"
        );
        if (!m.Success) return fallback;
        return m.Groups[1].Value == "true";
    }

    private static void WriterLoop() {
        try {
            foreach (string line in _outQueue.GetConsumingEnumerable()) {
                Console.Out.WriteLine(line);
                Console.Out.Flush();
            }
        } catch {
            // Queue completed or stdout closed
        }
    }

    private static void ReaderLoop() {
        try {
            while (true) {
                string line = Console.In.ReadLine();
                if (line == null) break;
                if (string.IsNullOrWhiteSpace(line)) continue;
                string cmd = ExtractJsonString(line, "cmd");
                if (cmd == "configure") {
                    bool en = ExtractJsonBool(line, "enabled", true);
                    string sd = ExtractJsonString(line, "side") ?? "right";
                    string tm = ExtractJsonString(line, "triggerMode") ?? "edge_instant";
                    int dwell = ExtractJsonInt(line, "dwellMs", 400);
                    Configure(en, sd, tm, dwell);
                } else if (cmd == "capture") {
                    CaptureNow();
                } else if (cmd == "release") {
                    int rx = ExtractJsonInt(line, "x", 0);
                    int ry = ExtractJsonInt(line, "y", 0);
                    ReleaseToPoint(rx, ry);
                } else if (cmd == "exit") {
                    StopLoop();
                    return;
                }
            }
        } catch {
            // Ignore stream close
        } finally {
            StopLoop();
        }
    }

    public static void Run() {
        InitDpi();
        Thread writerThread = new Thread(new ThreadStart(WriterLoop));
        writerThread.IsBackground = true;
        writerThread.Start();

        Thread readerThread = new Thread(new ThreadStart(ReaderLoop));
        readerThread.IsBackground = true;
        readerThread.Start();

        RunMessageLoop();
        try {
            writerThread.Join(500);
        } catch {
            // Ignore join interruption
        }
    }
}
'@

[LinkFlowEdgeHook]::Run()
`.trim();
}

const VALID_BUTTONS = new Set<UhidMouseButton>(['left', 'right', 'middle', 'x1', 'x2']);

/**
 * PowerShell フックワーカーの stdout 1行 JSON をパースする。
 */
export function parseWin32HookEventLine(line: string): Win32HookEvent | null {
  const trimmed = line.trim();
  if (!trimmed.startsWith('{')) return null;
  let parsed: Record<string, unknown>;
  try {
    parsed = JSON.parse(trimmed) as Record<string, unknown>;
  } catch {
    return null;
  }

  switch (parsed.event) {
    case 'ready':
      return { event: 'ready' };
    case 'edge_enter':
    case 'captured': {
      if (
        typeof parsed.yRatio !== 'number' ||
        typeof parsed.anchorX !== 'number' ||
        typeof parsed.anchorY !== 'number' ||
        typeof parsed.vLeft !== 'number' ||
        typeof parsed.vTop !== 'number' ||
        typeof parsed.vWidth !== 'number' ||
        typeof parsed.vHeight !== 'number'
      ) {
        return null;
      }
      return {
        event: parsed.event,
        yRatio: parsed.yRatio,
        anchorX: parsed.anchorX,
        anchorY: parsed.anchorY,
        vLeft: parsed.vLeft,
        vTop: parsed.vTop,
        vWidth: parsed.vWidth,
        vHeight: parsed.vHeight
      };
    }
    case 'move':
      if (typeof parsed.dx !== 'number' || typeof parsed.dy !== 'number') return null;
      return { event: 'move', dx: parsed.dx, dy: parsed.dy };
    case 'mouse_button':
      if (
        typeof parsed.button !== 'string' ||
        !VALID_BUTTONS.has(parsed.button as UhidMouseButton) ||
        typeof parsed.down !== 'boolean'
      ) {
        return null;
      }
      return {
        event: 'mouse_button',
        button: parsed.button as UhidMouseButton,
        down: parsed.down
      };
    case 'mouse_wheel':
      if (typeof parsed.v !== 'number' || typeof parsed.h !== 'number') return null;
      return { event: 'mouse_wheel', v: parsed.v, h: parsed.h };
    case 'key':
      if (
        typeof parsed.vk !== 'number' ||
        typeof parsed.scan !== 'number' ||
        typeof parsed.ext !== 'boolean' ||
        typeof parsed.down !== 'boolean'
      ) {
        return null;
      }
      return {
        event: 'key',
        vk: parsed.vk,
        scan: parsed.scan,
        ext: parsed.ext,
        down: parsed.down
      };
    case 'escape':
    case 'hotkey_release':
    case 'released':
      return { event: parsed.event };
    case 'error':
      return {
        event: 'error',
        message: typeof parsed.message === 'string' ? parsed.message : 'Win32 hook error'
      };
    default:
      return null;
  }
}

function defaultSpawnEdgeHook(): EdgeHookChildProcessLike {
  const scriptPath = path.join(
    os.tmpdir(),
    `linkflow-edge-hook-${process.pid}-${Date.now()}.ps1`
  );
  // Windows PowerShell 5.1 で UTF-8 として確実に解釈されるよう BOM 付きで書き出す
  fs.writeFileSync(scriptPath, `\uFEFF${buildWin32EdgeHookScript()}`, 'utf8');

  const cleanupScriptFile = () => {
    try {
      if (fs.existsSync(scriptPath)) {
        fs.unlinkSync(scriptPath);
      }
    } catch {
      // ignore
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

export interface Win32EdgeHookManagerOptions {
  platform?: NodeJS.Platform;
  spawnHookProcess?: SpawnEdgeHookRunner;
  onEvent?: (event: Win32HookEvent) => void;
  onExit?: (reason: string) => void;
}

/**
 * Windows 低レベルフックワーカーの起動・設定送信・キャプチャ/復帰・安全終了を管理するクラス。
 */
export class Win32EdgeHookManager {
  private readonly platform: NodeJS.Platform;
  private readonly spawnHookProcess: SpawnEdgeHookRunner;
  private readonly onEvent?: (event: Win32HookEvent) => void;
  private readonly onExit?: (reason: string) => void;

  private child: EdgeHookChildProcessLike | null = null;
  private rl: readline.Interface | null = null;
  private stopping = false;

  constructor(options: Win32EdgeHookManagerOptions = {}) {
    this.platform = options.platform ?? process.platform;
    this.spawnHookProcess = options.spawnHookProcess ?? defaultSpawnEdgeHook;
    this.onEvent = options.onEvent;
    this.onExit = options.onExit;
  }

  isRunning(): boolean {
    return this.child !== null && !this.child.killed;
  }

  async start(initialConfig?: Win32EdgeHookConfig): Promise<void> {
    if (this.isRunning()) {
      if (initialConfig) {
        this.configure(initialConfig);
      }
      return;
    }
    if (this.platform !== 'win32') {
      throw new Error('Win32 画面端フックは Windows 環境でのみ動作します');
    }

    this.stopping = false;
    const child = this.spawnHookProcess();
    this.child = child;

    const rl = readline.createInterface({ input: child.stdout });
    this.rl = rl;

    const stderrChunks: string[] = [];
    child.stderr?.on('data', (chunk: Buffer | string) => {
      stderrChunks.push(typeof chunk === 'string' ? chunk : chunk.toString('utf8'));
    });

    await new Promise<void>((resolve, reject) => {
      let settled = false;
      const timer = setTimeout(() => {
        if (settled) return;
        settled = true;
        void this.stop().then(() => {
          const stderrText = stderrChunks.join('').trim();
          reject(
            new Error(
              stderrText
                ? `画面端フックの起動がタイムアウトしました: ${stderrText.slice(0, 300)}`
                : '画面端フックの起動がタイムアウトしました'
            )
          );
        });
      }, 10000);

      rl.on('line', (line) => {
        const parsed = parseWin32HookEventLine(line);
        if (!parsed) return;

        if (!settled) {
          if (parsed.event === 'ready') {
            settled = true;
            clearTimeout(timer);
            if (initialConfig) {
              this.configure(initialConfig);
            }
            this.onEvent?.(parsed);
            resolve();
            return;
          }
          if (parsed.event === 'error') {
            settled = true;
            clearTimeout(timer);
            reject(new Error(parsed.message));
            return;
          }
        }

        this.onEvent?.(parsed);
      });

      child.on('error', (err) => {
        if (this.child === child) {
          this.child = null;
          this.rl?.close();
          this.rl = null;
        }
        if (!settled) {
          settled = true;
          clearTimeout(timer);
          reject(err);
          return;
        }
        if (!this.stopping) {
          this.onExit?.(`画面端フックエラー: ${err.message}`);
        }
      });

      child.on('exit', (code) => {
        if (this.child === child) {
          this.child = null;
          this.rl?.close();
          this.rl = null;
        }
        if (!settled) {
          settled = true;
          clearTimeout(timer);
          const stderrText = stderrChunks.join('').trim();
          reject(
            new Error(
              stderrText
                ? `画面端フックが起動前に終了しました (code=${code}): ${stderrText.slice(0, 300)}`
                : `画面端フックが起動前に終了しました (code=${code})`
            )
          );
          return;
        }
        if (!this.stopping) {
          this.onExit?.(`画面端フックが終了しました (code=${code})`);
        }
      });
    });
  }

  private writeCommand(cmd: Record<string, unknown>): void {
    const child = this.child;
    if (!child || child.killed || !child.stdin.writable) return;
    try {
      child.stdin.write(`${JSON.stringify(cmd)}\n`, 'utf8');
    } catch {
      // 書き込み失敗時は exit リスナーで処理
    }
  }

  configure(config: Win32EdgeHookConfig): void {
    this.writeCommand({
      cmd: 'configure',
      enabled: config.enabled,
      side: config.side,
      triggerMode: config.triggerMode,
      dwellMs: config.dwellMs
    });
  }

  capture(): void {
    this.writeCommand({ cmd: 'capture' });
  }

  release(x: number, y: number): void {
    this.writeCommand({
      cmd: 'release',
      x: Math.round(x),
      y: Math.round(y)
    });
  }

  async stop(): Promise<void> {
    this.stopping = true;
    const child = this.child;
    if (!child) {
      this.rl?.close();
      this.rl = null;
      return;
    }

    try {
      if (child.stdin.writable) {
        child.stdin.write(`${JSON.stringify({ cmd: 'exit' })}\n`, 'utf8');
        child.stdin.end();
      }
    } catch {
      // 終了時は無視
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
