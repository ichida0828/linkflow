import { execFile, spawn } from 'node:child_process';
import crypto from 'node:crypto';
import fs from 'node:fs';
import net from 'node:net';
import type { SeamlessCursorSide } from './protocol';

export const SCRCPY_SERVER_VERSION = '5.0.1';
export const SCRCPY_DEVICE_SERVER_PATH = '/data/local/tmp/scrcpy-server.jar';

export const CONTROL_MSG_TYPE_INJECT_KEYCODE = 0;
export const CONTROL_MSG_TYPE_UHID_CREATE = 12;
export const CONTROL_MSG_TYPE_UHID_INPUT = 13;
export const CONTROL_MSG_TYPE_UHID_DESTROY = 14;

export const UHID_MOUSE_ID = 1;
export const UHID_KEYBOARD_ID = 2;

export type UhidMouseButton = 'left' | 'right' | 'middle' | 'x1' | 'x2';

const MOUSE_BUTTON_BITS: Record<UhidMouseButton, number> = {
  left: 0x01,
  right: 0x02,
  middle: 0x04,
  x1: 0x08,
  x2: 0x10
};

/**
 * 5ボタン + X/Y 相対移動 + 垂直ホイール + 水平ホイール (AC Pan) を備えた 5バイト HID マウス記述子。
 * レポートレイアウト: [buttons(u8), dx(i8), dy(i8), vwheel(i8), hwheel(i8)]
 */
export const HID_MOUSE_REPORT_DESC = Buffer.from([
  0x05, 0x01, // Usage Page (Generic Desktop)
  0x09, 0x02, // Usage (Mouse)
  0xa1, 0x01, // Collection (Application)
  0x09, 0x01, //   Usage (Pointer)
  0xa1, 0x00, //   Collection (Physical)
  0x05, 0x09, //     Usage Page (Buttons)
  0x19, 0x01, //     Usage Minimum (Button 1)
  0x29, 0x05, //     Usage Maximum (Button 5)
  0x15, 0x00, //     Logical Minimum (0)
  0x25, 0x01, //     Logical Maximum (1)
  0x95, 0x05, //     Report Count (5)
  0x75, 0x01, //     Report Size (1)
  0x81, 0x02, //     Input (Data, Variable, Absolute)
  0x95, 0x01, //     Report Count (1)
  0x75, 0x03, //     Report Size (3)
  0x81, 0x03, //     Input (Constant) - padding
  0x05, 0x01, //     Usage Page (Generic Desktop)
  0x09, 0x30, //     Usage (X)
  0x09, 0x31, //     Usage (Y)
  0x09, 0x38, //     Usage (Wheel)
  0x15, 0x81, //     Logical Minimum (-127)
  0x25, 0x7f, //     Logical Maximum (127)
  0x75, 0x08, //     Report Size (8)
  0x95, 0x03, //     Report Count (3)
  0x81, 0x06, //     Input (Data, Variable, Relative)
  0x05, 0x0c, //     Usage Page (Consumer)
  0x0a, 0x38, 0x02, // Usage (AC Pan)
  0x15, 0x81, //     Logical Minimum (-127)
  0x25, 0x7f, //     Logical Maximum (127)
  0x75, 0x08, //     Report Size (8)
  0x95, 0x01, //     Report Count (1)
  0x81, 0x06, //     Input (Data, Variable, Relative)
  0xc0, //       End Collection (Physical)
  0xc0 //        End Collection (Application)
]);

/**
 * 8バイト Boot Keyboard + JIS キー (Usage 0xe7 まで) 対応の HID キーボード記述子。
 * レポートレイアウト: [modifierMask(u8), reserved(0), k0, k1, k2, k3, k4, k5]
 */
export const HID_KEYBOARD_REPORT_DESC = Buffer.from([
  0x05, 0x01, // Usage Page (Generic Desktop)
  0x09, 0x06, // Usage (Keyboard)
  0xa1, 0x01, // Collection (Application)
  0x05, 0x07, //   Usage Page (Key Codes)
  0x19, 0xe0, //   Usage Minimum (224 - Left Ctrl)
  0x29, 0xe7, //   Usage Maximum (231 - Right GUI)
  0x15, 0x00, //   Logical Minimum (0)
  0x25, 0x01, //   Logical Maximum (1)
  0x75, 0x01, //   Report Size (1)
  0x95, 0x08, //   Report Count (8)
  0x81, 0x02, //   Input (Data, Variable, Absolute) - Modifier byte
  0x95, 0x01, //   Report Count (1)
  0x75, 0x08, //   Report Size (8)
  0x81, 0x01, //   Input (Constant) - Reserved byte
  0x95, 0x05, //   Report Count (5)
  0x75, 0x01, //   Report Size (1)
  0x05, 0x08, //   Usage Page (LEDs)
  0x19, 0x01, //   Usage Minimum (Num Lock)
  0x29, 0x05, //   Usage Maximum (Kana)
  0x91, 0x02, //   Output (Data, Variable, Absolute) - LEDs
  0x95, 0x01, //   Report Count (1)
  0x75, 0x03, //   Report Size (3)
  0x91, 0x01, //   Output (Constant) - LED padding
  0x95, 0x06, //   Report Count (6)
  0x75, 0x08, //   Report Size (8)
  0x15, 0x00, //   Logical Minimum (0)
  0x26, 0xe7, 0x00, // Logical Maximum (231)
  0x05, 0x07, //   Usage Page (Key Codes)
  0x19, 0x00, //   Usage Minimum (0)
  0x29, 0xe7, //   Usage Maximum (231)
  0x81, 0x00, //   Input (Data, Array) - Key array (6 keys)
  0xc0 //        End Collection
]);

/**
 * scrcpy 5.0.1 TYPE_UHID_CREATE (12) パケットを組み立てる。
 * [u8 12][u16be id][u16be vendorId][u16be productId][u8 nameLen][utf8 name][u16be descLen][bytes reportDesc]
 */
export function encodeUhidCreate(
  id: number,
  vendorId: number,
  productId: number,
  name: string,
  reportDesc: Buffer
): Buffer {
  const nameBuf = Buffer.from(name, 'utf8');
  if (nameBuf.length > 255) {
    throw new Error(`UHID device name exceeds 255 bytes: ${nameBuf.length}`);
  }
  const buf = Buffer.allocUnsafe(1 + 2 + 2 + 2 + 1 + nameBuf.length + 2 + reportDesc.length);
  let offset = 0;
  buf.writeUInt8(CONTROL_MSG_TYPE_UHID_CREATE, offset);
  offset += 1;
  buf.writeUInt16BE(id & 0xffff, offset);
  offset += 2;
  buf.writeUInt16BE(vendorId & 0xffff, offset);
  offset += 2;
  buf.writeUInt16BE(productId & 0xffff, offset);
  offset += 2;
  buf.writeUInt8(nameBuf.length, offset);
  offset += 1;
  nameBuf.copy(buf, offset);
  offset += nameBuf.length;
  buf.writeUInt16BE(reportDesc.length & 0xffff, offset);
  offset += 2;
  reportDesc.copy(buf, offset);
  return buf;
}

/**
 * scrcpy 5.0.1 TYPE_UHID_INPUT (13) パケットを組み立てる。
 * [u8 13][u16be id][u16be reportLen][bytes report]
 */
export function encodeUhidInput(id: number, report: Buffer): Buffer {
  const buf = Buffer.allocUnsafe(1 + 2 + 2 + report.length);
  buf.writeUInt8(CONTROL_MSG_TYPE_UHID_INPUT, 0);
  buf.writeUInt16BE(id & 0xffff, 1);
  buf.writeUInt16BE(report.length & 0xffff, 3);
  report.copy(buf, 5);
  return buf;
}

/**
 * scrcpy 5.0.1 TYPE_UHID_DESTROY (14) パケットを組み立てる。
 * [u8 14][u16be id]
 */
export function encodeUhidDestroy(id: number): Buffer {
  const buf = Buffer.allocUnsafe(3);
  buf.writeUInt8(CONTROL_MSG_TYPE_UHID_DESTROY, 0);
  buf.writeUInt16BE(id & 0xffff, 1);
  return buf;
}

/**
 * scrcpy 5.0.1 TYPE_INJECT_KEYCODE (0) パケットを組み立てる。
 * [u8 0][u8 action (0=DOWN, 1=UP)][i32be keycode][i32be repeat][i32be metaState]
 */
export function encodeInjectKeycode(
  action: 0 | 1,
  keycode: number,
  repeat = 0,
  metaState = 0
): Buffer {
  const buf = Buffer.allocUnsafe(14);
  buf.writeUInt8(CONTROL_MSG_TYPE_INJECT_KEYCODE, 0);
  buf.writeUInt8(action, 1);
  buf.writeInt32BE(keycode, 2);
  buf.writeInt32BE(repeat, 6);
  buf.writeInt32BE(metaState, 10);
  return buf;
}

function clampSignedByteChunk(remaining: number): number {
  if (remaining > 127) return 127;
  if (remaining < -127) return -127;
  return remaining;
}

/**
 * 任意の相対移動量・ホイール量を [-127, 127] 範囲の 5 バイト HID マウスレポート列に分割する。
 * ボタン変更のみ等ですべて 0 の場合も必ず 1 件以上のレポートを返す。
 */
export function buildMouseReports(
  buttonsMask: number,
  dx: number,
  dy: number,
  vwheel = 0,
  hwheel = 0
): Buffer[] {
  const maskedButtons = buttonsMask & 0x1f;
  let remX = Math.trunc(dx);
  let remY = Math.trunc(dy);
  let remV = Math.trunc(vwheel);
  let remH = Math.trunc(hwheel);

  const reports: Buffer[] = [];
  do {
    const cx = clampSignedByteChunk(remX);
    const cy = clampSignedByteChunk(remY);
    const cv = clampSignedByteChunk(remV);
    const ch = clampSignedByteChunk(remH);

    const report = Buffer.allocUnsafe(5);
    report.writeUInt8(maskedButtons, 0);
    report.writeInt8(cx, 1);
    report.writeInt8(cy, 2);
    report.writeInt8(cv, 3);
    report.writeInt8(ch, 4);
    reports.push(report);

    remX -= cx;
    remY -= cy;
    remV -= cv;
    remH -= ch;
  } while (remX !== 0 || remY !== 0 || remV !== 0 || remH !== 0);

  return reports;
}

export interface WinVkHidMapping {
  modifierBit?: number;
  usage?: number;
}

const WIN_VK_MODIFIERS: Record<number, number> = {
  0xa0: 0x02, // VK_LSHIFT
  0x10: 0x02, // VK_SHIFT (汎用フォールバック)
  0xa1: 0x20, // VK_RSHIFT
  0xa2: 0x01, // VK_LCONTROL
  0x11: 0x01, // VK_CONTROL
  0xa3: 0x10, // VK_RCONTROL
  0xa4: 0x04, // VK_LMENU
  0x12: 0x04, // VK_MENU
  0xa5: 0x40, // VK_RMENU
  0x5b: 0x08, // VK_LWIN
  0x5c: 0x80 // VK_RWIN
};

const WIN_VK_TO_HID_USAGE: Record<number, number> = {
  0x08: 0x2a, // Backspace
  0x09: 0x2b, // Tab
  0x0d: 0x28, // Enter (Return)
  0x13: 0x48, // Pause
  0x14: 0x39, // Caps Lock
  0x1b: 0x29, // Escape
  0x1c: 0x8a, // IME 変換 (VK_CONVERT) -> Keyboard International4
  0x1d: 0x8b, // IME 無変換 (VK_NONCONVERT) -> Keyboard International5
  0x20: 0x2c, // Space
  0x21: 0x4b, // Page Up
  0x22: 0x4e, // Page Down
  0x23: 0x4d, // End
  0x24: 0x4a, // Home
  0x25: 0x50, // Left Arrow
  0x26: 0x52, // Up Arrow
  0x27: 0x4f, // Right Arrow
  0x28: 0x51, // Down Arrow
  0x2c: 0x46, // Print Screen
  0x2d: 0x49, // Insert
  0x2e: 0x4c, // Delete
  0x5d: 0x65, // Applications / Context Menu
  // テンキー (0x60..0x6F)
  0x60: 0x62, // Numpad 0
  0x61: 0x59, // Numpad 1
  0x62: 0x5a, // Numpad 2
  0x63: 0x5b, // Numpad 3
  0x64: 0x5c, // Numpad 4
  0x65: 0x5d, // Numpad 5
  0x66: 0x5e, // Numpad 6
  0x67: 0x5f, // Numpad 7
  0x68: 0x60, // Numpad 8
  0x69: 0x61, // Numpad 9
  0x6a: 0x55, // Numpad *
  0x6b: 0x57, // Numpad +
  0x6d: 0x56, // Numpad -
  0x6e: 0x63, // Numpad .
  0x6f: 0x54, // Numpad /
  0x90: 0x53, // Num Lock
  0x91: 0x47, // Scroll Lock
  // OEM 記号類
  0xba: 0x33, // ;: (JIS :*)
  0xbb: 0x2e, // =+ (JIS ;+)
  0xbc: 0x36, // ,<
  0xbd: 0x2d, // -_
  0xbe: 0x37, // .>
  0xbf: 0x38, // /?
  0xc0: 0x35, // `~ (JIS @`)
  0xdb: 0x2f, // [{
  0xdc: 0x89, // JIS ¥| (VK_OEM_5 / International3)
  0xdd: 0x30, // ]}
  0xde: 0x34, // '" (JIS ^~)
  0xe2: 0x87, // JIS \_ (VK_OEM_102 / International1)
  // 日本語 IME キー
  0xf0: 0x39, // 英数 (CapsLock)
  0xf2: 0x88, // カタカナ/ひらがな/ローマ字 (International2)
  0xf3: 0x35, // 半角/全角 (`~ / Grave)
  0xf4: 0x35, // 半角/全角 (`~ / Grave)
  0xf5: 0x35 // Kanji
};

/**
 * Windows 仮想キーコード (VK) を USB HID キーボード修飾ビット / Usage ID へ変換する。
 */
export function mapWinVkToHid(
  vkCode: number,
  scanCode?: number,
  isExtended?: boolean
): WinVkHidMapping {
  // 修飾キー（左右 Ctrl / Shift / Alt / Win）
  if (vkCode in WIN_VK_MODIFIERS) {
    let modBit = WIN_VK_MODIFIERS[vkCode];
    if (vkCode === 0x10 && scanCode === 0x36) modBit = 0x20;
    if (vkCode === 0x11 && isExtended) modBit = 0x10;
    if (vkCode === 0x12 && isExtended) modBit = 0x40;
    return { modifierBit: modBit };
  }

  // アルファベット A..Z (0x41..0x5A -> 0x04..0x1D)
  if (vkCode >= 0x41 && vkCode <= 0x5a) {
    return { usage: 0x04 + (vkCode - 0x41) };
  }

  // 数字 1..9 (0x31..0x39 -> 0x1E..0x26), 0 (0x30 -> 0x27)
  if (vkCode >= 0x31 && vkCode <= 0x39) {
    return { usage: 0x1e + (vkCode - 0x31) };
  }
  if (vkCode === 0x30) {
    return { usage: 0x27 };
  }

  // ファンクションキー F1..F12 (0x70..0x7B -> 0x3A..0x45)
  if (vkCode >= 0x70 && vkCode <= 0x7b) {
    return { usage: 0x3a + (vkCode - 0x70) };
  }

  // テンキー Enter (VK_RETURN + extended)
  if (vkCode === 0x0d && isExtended) {
    return { usage: 0x58 };
  }

  if (vkCode in WIN_VK_TO_HID_USAGE) {
    return { usage: WIN_VK_TO_HID_USAGE[vkCode] };
  }

  return {};
}

/**
 * 8バイト HID キーボード状態（修飾キー + 最大 6 同時押しキー）を管理する。
 */
export class HidKeyboardState {
  private modifierMask = 0;
  private readonly pressedUsages: number[] = [];

  applyKey(
    vkCode: number,
    down: boolean,
    scanCode?: number,
    isExtended?: boolean
  ): Buffer | null {
    const mapped = mapWinVkToHid(vkCode, scanCode, isExtended);
    if (mapped.modifierBit !== undefined) {
      const nextMask = down
        ? this.modifierMask | mapped.modifierBit
        : this.modifierMask & ~mapped.modifierBit;
      if (nextMask === this.modifierMask) {
        return null;
      }
      this.modifierMask = nextMask;
      return this.toReport();
    }

    if (mapped.usage !== undefined) {
      const idx = this.pressedUsages.indexOf(mapped.usage);
      if (down) {
        if (idx !== -1) {
          return null;
        }
        if (this.pressedUsages.length >= 6) {
          this.pressedUsages.shift();
        }
        this.pressedUsages.push(mapped.usage);
      } else {
        if (idx === -1) {
          return null;
        }
        this.pressedUsages.splice(idx, 1);
      }
      return this.toReport();
    }

    return null;
  }

  reset(): Buffer {
    this.modifierMask = 0;
    this.pressedUsages.length = 0;
    return Buffer.alloc(8, 0);
  }

  toReport(): Buffer {
    const buf = Buffer.alloc(8, 0);
    buf.writeUInt8(this.modifierMask & 0xff, 0);
    for (let i = 0; i < Math.min(6, this.pressedUsages.length); i++) {
      buf.writeUInt8(this.pressedUsages[i] & 0xff, 2 + i);
    }
    return buf;
  }
}

/**
 * `adb shell wm size` の出力から画面解像度を解析する（Override size を優先）。
 */
export function parseWmSizeOutput(stdout: string): { width: number; height: number } | null {
  const overrideMatch = /Override\s+size:\s*(\d+)x(\d+)/i.exec(stdout);
  if (overrideMatch) {
    const width = Number(overrideMatch[1]);
    const height = Number(overrideMatch[2]);
    if (width > 0 && height > 0) return { width, height };
  }
  const physicalMatch = /Physical\s+size:\s*(\d+)x(\d+)/i.exec(stdout);
  if (physicalMatch) {
    const width = Number(physicalMatch[1]);
    const height = Number(physicalMatch[2]);
    if (width > 0 && height > 0) return { width, height };
  }
  return null;
}

/**
 * Xperia 内の論理カーソル位置を追跡し、PC 端からの進入位置合わせと反対端でのシームレス復帰を判定する。
 */
export class PhoneCursorTracker {
  private displayWidth: number;
  private displayHeight: number;
  private pcEdgeSide: SeamlessCursorSide;
  private readonly sensitivity: number;
  private readonly returnOvershootPx: number;

  private x = 0;
  private y = 0;
  private overshoot = 0;

  constructor(options?: {
    displayWidth?: number;
    displayHeight?: number;
    pcEdgeSide?: SeamlessCursorSide;
    sensitivity?: number;
    returnOvershootPx?: number;
  }) {
    this.displayWidth = Math.max(100, options?.displayWidth ?? 1080);
    this.displayHeight = Math.max(100, options?.displayHeight ?? 2340);
    this.pcEdgeSide = options?.pcEdgeSide ?? 'right';
    this.sensitivity = options?.sensitivity ?? 1.0;
    this.returnOvershootPx = options?.returnOvershootPx ?? 18;
  }

  setDisplaySize(width: number, height: number): void {
    if (Number.isFinite(width) && width >= 100) {
      this.displayWidth = Math.round(width);
    }
    if (Number.isFinite(height) && height >= 100) {
      this.displayHeight = Math.round(height);
    }
  }

  getDisplaySize(): { width: number; height: number } {
    return { width: this.displayWidth, height: this.displayHeight };
  }

  getPosition(): { x: number; y: number } {
    return { x: this.x, y: this.y };
  }

  /**
   * PC の画面端から Xperia へ入った瞬間の座標とキャリブレーション相対移動シーケンスを計算する。
   * 右端配置なら Xperia 左端 (x=12)、左端配置なら Xperia 右端 (x=width-12) の同じ高さ (yRatio) へ合わせる。
   */
  enterFromPcEdge(
    pcEdgeSide: SeamlessCursorSide,
    yRatio: number
  ): Array<{ dx: number; dy: number }> {
    this.pcEdgeSide = pcEdgeSide;
    const clampedRatio = Number.isFinite(yRatio) ? Math.max(0.02, Math.min(0.98, yRatio)) : 0.5;
    const entryOffset = 12;
    const targetX = pcEdgeSide === 'right' ? entryOffset : Math.max(0, this.displayWidth - entryOffset);
    const targetY = Math.round(clampedRatio * this.displayHeight);

    this.x = targetX;
    this.y = targetY;
    this.overshoot = 0;

    // 確実に Android OS 側カーソルを端隅へ掃き出してから指定位置へ動かす
    const sweepDx = pcEdgeSide === 'right' ? -(this.displayWidth + 240) : this.displayWidth + 240;
    const sweepDy = -(this.displayHeight + 240);
    const alignDx = pcEdgeSide === 'right' ? entryOffset : -entryOffset;
    const alignDy = targetY;

    return [
      { dx: sweepDx, dy: sweepDy },
      { dx: alignDx, dy: alignDy }
    ];
  }

  /**
   * PC フックから届いた相対移動量を適用し、PC 側へ戻るべきか判定する。
   */
  applyMove(
    dx: number,
    dy: number
  ): { sendDx: number; sendDy: number; returnedToPc: boolean; returnYRatio: number } {
    const scaledDx = Math.round(dx * this.sensitivity);
    const scaledDy = Math.round(dy * this.sensitivity);

    this.y = Math.max(0, Math.min(this.displayHeight, this.y + scaledDy));

    if (this.pcEdgeSide === 'right') {
      const nextX = this.x + scaledDx;
      if (nextX < 0) {
        this.overshoot += -nextX;
        this.x = 0;
        if (this.overshoot >= this.returnOvershootPx) {
          this.overshoot = 0;
          return {
            sendDx: 0,
            sendDy: 0,
            returnedToPc: true,
            returnYRatio: this.y / Math.max(1, this.displayHeight)
          };
        }
      } else {
        if (scaledDx > 0) {
          this.overshoot = 0;
        }
        this.x = Math.min(this.displayWidth, nextX);
      }
    } else {
      const nextX = this.x + scaledDx;
      if (nextX > this.displayWidth) {
        this.overshoot += nextX - this.displayWidth;
        this.x = this.displayWidth;
        if (this.overshoot >= this.returnOvershootPx) {
          this.overshoot = 0;
          return {
            sendDx: 0,
            sendDy: 0,
            returnedToPc: true,
            returnYRatio: this.y / Math.max(1, this.displayHeight)
          };
        }
      } else {
        if (scaledDx < 0) {
          this.overshoot = 0;
        }
        this.x = Math.max(0, nextX);
      }
    }

    return {
      sendDx: scaledDx,
      sendDy: scaledDy,
      returnedToPc: false,
      returnYRatio: this.y / Math.max(1, this.displayHeight)
    };
  }
}

export type UhidExecRunner = (
  command: string,
  args: string[],
  timeoutMs?: number
) => Promise<{ stdout: string; stderr: string }>;

export interface UhidChildProcessLike {
  killed?: boolean;
  kill(signal?: NodeJS.Signals | number): boolean;
  on(event: 'exit', listener: (code: number | null, signal: NodeJS.Signals | null) => void): this;
  on(event: 'error', listener: (err: Error) => void): this;
  stderr?: {
    on(event: 'data', listener: (chunk: Buffer | string) => void): unknown;
  } | null;
}

export type UhidSpawnRunner = (command: string, args: string[]) => UhidChildProcessLike;

export interface UhidSocketLike {
  writable: boolean;
  write(chunk: Buffer): boolean;
  end(): void;
  destroy(): void;
  setNoDelay?(noDelay: boolean): void;
  on(event: 'data', listener: (chunk: Buffer) => void): this;
  on(event: 'close', listener: (hadError: boolean) => void): this;
  on(event: 'error', listener: (err: Error) => void): this;
  once(event: 'connect', listener: () => void): this;
  once(event: 'error', listener: (err: Error) => void): this;
  once(event: 'close', listener: (hadError: boolean) => void): this;
}

export type UhidSocketFactory = (port: number, host: string) => UhidSocketLike;

function defaultExecRunner(
  command: string,
  args: string[],
  timeoutMs = 8000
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

function defaultSpawnRunner(command: string, args: string[]): UhidChildProcessLike {
  return spawn(command, args, {
    windowsHide: true,
    stdio: ['ignore', 'ignore', 'pipe']
  });
}

function allocateEphemeralPort(): Promise<number> {
  return new Promise((resolve, reject) => {
    const srv = net.createServer();
    srv.unref();
    srv.on('error', reject);
    srv.listen(0, '127.0.0.1', () => {
      const addr = srv.address();
      if (!addr || typeof addr === 'string') {
        srv.close(() => reject(new Error('空き TCP ポートの確保に失敗しました')));
        return;
      }
      const { port } = addr;
      srv.close((closeErr) => {
        if (closeErr) reject(closeErr);
        else resolve(port);
      });
    });
  });
}

/** scrcpy-server → PC の DeviceMessage 種別（scrcpy 5.x の DeviceMessageWriter と同じ並び） */
export const DEVICE_MSG_TYPE_CLIPBOARD = 0;
export const DEVICE_MSG_TYPE_ACK_CLIPBOARD = 1;
export const DEVICE_MSG_TYPE_UHID_OUTPUT = 2;
/** 壊れたデータで巨大なバッファを抱えないための上限（scrcpy のクリップボード上限 256KiB より余裕を持たせる） */
const DEVICE_MSG_MAX_BYTES = 1 << 20;

/**
 * scrcpy-server の制御ソケットから届く DeviceMessage を切り出し、クリップボード変化だけを取り出す。
 * 形式: CLIPBOARD = [type u8][len u32 BE][UTF-8 本文] / ACK_CLIPBOARD = [type][seq u64] / UHID_OUTPUT = [type][id u16][size u16][data]
 */
export class ScrcpyDeviceMessageParser {
  private buf: Buffer = Buffer.alloc(0);

  constructor(private readonly onClipboard: (text: string) => void) {}

  push(chunk: Buffer): void {
    if (chunk.length === 0) return;
    this.buf = this.buf.length > 0 ? Buffer.concat([this.buf, chunk]) : Buffer.from(chunk);
    for (;;) {
      if (this.buf.length < 1) return;
      const type = this.buf[0];
      let need: number;
      if (type === DEVICE_MSG_TYPE_CLIPBOARD) {
        if (this.buf.length < 5) return;
        const len = this.buf.readUInt32BE(1);
        if (len > DEVICE_MSG_MAX_BYTES) {
          this.buf = Buffer.alloc(0);
          return;
        }
        need = 5 + len;
        if (this.buf.length < need) return;
        const text = this.buf.toString('utf8', 5, need);
        this.buf = this.buf.subarray(need);
        if (text.length > 0) this.onClipboard(text);
        continue;
      }
      if (type === DEVICE_MSG_TYPE_ACK_CLIPBOARD) {
        need = 9;
      } else if (type === DEVICE_MSG_TYPE_UHID_OUTPUT) {
        if (this.buf.length < 5) return;
        need = 5 + this.buf.readUInt16BE(3);
      } else {
        // 未知の種別は区切りが分からないので捨てて次のメッセージから読み直す
        this.buf = Buffer.alloc(0);
        return;
      }
      if (this.buf.length < need) return;
      this.buf = this.buf.subarray(need);
    }
  }
}

export interface ScrcpyUhidSessionOptions {
  adbCommand: string;
  scrcpyServerPath: string;
  serial: string;
  execRunner?: UhidExecRunner;
  spawnRunner?: UhidSpawnRunner;
  socketFactory?: UhidSocketFactory;
  portAllocator?: () => Promise<number>;
  onDisconnected?: (reason: string) => void;
  /** 仮想マウス・キーボードを登録するか（既定 true。クリップボード監視だけなら false） */
  createUhidDevices?: boolean;
  /** 起動時に画面を点けるか（既定 true） */
  powerOn?: boolean;
  /** 終了時に scrcpy の後片付けプロセスを動かすか（既定 true） */
  cleanup?: boolean;
  /** スマホでコピーされた文字列を受け取る（scrcpy の clipboard_autosync） */
  onDeviceClipboard?: (text: string) => void;
}

/**
 * Node.js から scrcpy-server 5.0.1 へヘッドレス接続し、UHID 仮想マウス／キーボードを制御するセッション。
 * SDL ウィンドウ（左 Alt 切替）を使わず直接制御ソケットへ UHID レポートを流し込む。
 */
export class ScrcpyUhidSession {
  private readonly adbCommand: string;
  private readonly scrcpyServerPath: string;
  private readonly serial: string;
  private readonly execRunner: UhidExecRunner;
  private readonly spawnRunner: UhidSpawnRunner;
  private readonly socketFactory: UhidSocketFactory;
  private readonly portAllocator: () => Promise<number>;
  private readonly onDisconnected?: (reason: string) => void;
  private readonly createUhidDevices: boolean;
  private readonly powerOn: boolean;
  private readonly cleanup: boolean;
  private readonly onDeviceClipboard?: (text: string) => void;
  /** ハンドシェイクの最初の受信で dummy byte の後ろに続いていたデータ */
  private initialRemainder: Buffer | null = null;

  private serverProcess: UhidChildProcessLike | null = null;
  private controlSocket: UhidSocketLike | null = null;
  private localPort: number | null = null;
  private connected = false;
  private disconnecting = false;
  private buttonsMask = 0;
  private readonly keyboardState = new HidKeyboardState();
  private displaySize: { width: number; height: number } = { width: 1080, height: 2340 };

  constructor(options: ScrcpyUhidSessionOptions) {
    this.adbCommand = options.adbCommand;
    this.scrcpyServerPath = options.scrcpyServerPath;
    this.serial = options.serial;
    this.execRunner = options.execRunner ?? defaultExecRunner;
    this.spawnRunner = options.spawnRunner ?? defaultSpawnRunner;
    this.socketFactory =
      options.socketFactory ?? ((port, host) => net.createConnection({ port, host }));
    this.portAllocator = options.portAllocator ?? allocateEphemeralPort;
    this.onDisconnected = options.onDisconnected;
    this.createUhidDevices = options.createUhidDevices ?? true;
    this.powerOn = options.powerOn ?? true;
    this.cleanup = options.cleanup ?? true;
    this.onDeviceClipboard = options.onDeviceClipboard;
  }

  isConnected(): boolean {
    return this.connected;
  }

  getSerial(): string {
    return this.serial;
  }

  getDisplaySize(): { width: number; height: number } {
    return { ...this.displaySize };
  }

  async connect(): Promise<{ width: number; height: number }> {
    if (this.connected) {
      return this.getDisplaySize();
    }
    this.disconnecting = false;

    // 1. Android 画面解像度を取得（失敗時は 1080x2340 フォールバック）
    try {
      const { stdout } = await this.execRunner(
        this.adbCommand,
        ['-s', this.serial, 'shell', 'wm', 'size'],
        5000
      );
      const parsed = parseWmSizeOutput(stdout);
      if (parsed) {
        this.displaySize = parsed;
      }
    } catch {
      // 既定値を維持
    }

    // 2. scrcpy-server 5.0.1 を端末へ配置（サイズ一致時は転送スキップして Tailscale 接続を高速化）
    let needPush = true;
    try {
      const localSize = fs.statSync(this.scrcpyServerPath).size;
      if (localSize > 0) {
        const { stdout } = await this.execRunner(
          this.adbCommand,
          ['-s', this.serial, 'shell', 'stat', '-c', '%s', SCRCPY_DEVICE_SERVER_PATH],
          5000
        );
        if (stdout.trim() === String(localSize)) {
          needPush = false;
        }
      }
    } catch {
      needPush = true;
    }

    if (needPush) {
      await this.execRunner(
        this.adbCommand,
        ['-s', this.serial, 'push', this.scrcpyServerPath, SCRCPY_DEVICE_SERVER_PATH],
        25000
      );
    }

    // 3. 空きポート確保 & SCID (31-bit 正整数 hex8)
    const localPort = await this.portAllocator();
    const scid = crypto.randomInt(1, 0x7fffffff);
    const scidHex = scid.toString(16).padStart(8, '0');

    await this.execRunner(
      this.adbCommand,
      ['-s', this.serial, 'forward', `tcp:${localPort}`, `localabstract:scrcpy_${scidHex}`],
      8000
    );
    this.localPort = localPort;

    try {
      // 4. control=true, video=false, audio=false でヘッドレスサーバー起動
      const serverArgs = [
        '-s',
        this.serial,
        'shell',
        `CLASSPATH=${SCRCPY_DEVICE_SERVER_PATH}`,
        'app_process',
        '/',
        'com.genymobile.scrcpy.Server',
        SCRCPY_SERVER_VERSION,
        `scid=${scidHex}`,
        'tunnel_forward=true',
        'video=false',
        'audio=false',
        'control=true',
        'send_dummy_byte=true',
        'send_device_meta=false',
        `cleanup=${this.cleanup}`,
        `power_on=${this.powerOn}`
      ];

      const stderrChunks: string[] = [];
      let exitedEarly = false;
      const proc = this.spawnRunner(this.adbCommand, serverArgs);
      this.serverProcess = proc;

      proc.stderr?.on('data', (chunk) => {
        stderrChunks.push(typeof chunk === 'string' ? chunk : chunk.toString('utf8'));
      });
      proc.on('exit', (code) => {
        exitedEarly = true;
        if (this.serverProcess === proc) {
          this.serverProcess = null;
        }
        if (this.connected && !this.disconnecting) {
          this.handleUnexpectedDisconnect(`scrcpy-server が終了しました (code=${code})`);
        }
      });
      proc.on('error', (err) => {
        exitedEarly = true;
        if (this.serverProcess === proc) {
          this.serverProcess = null;
        }
        if (this.connected && !this.disconnecting) {
          this.handleUnexpectedDisconnect(`scrcpy-server エラー: ${err.message}`);
        }
      });

      // 5. dummy byte (0x00) が届くまでローカル TCP 接続をリトライ
      const socket = await this.waitForControlSocket(localPort, () => exitedEarly, () =>
        stderrChunks.join('').trim()
      );
      this.controlSocket = socket;
      socket.setNoDelay?.(true);

      // サーバーからの DeviceMessage (clipboard 等) を読み続ける（読まないと受信バッファが詰まる）。
      // onDeviceClipboard があればスマホのコピーを取り出して渡す。
      const onClipboard = this.onDeviceClipboard;
      if (onClipboard) {
        const parser = new ScrcpyDeviceMessageParser((text) => {
          try {
            onClipboard(text);
          } catch {
            // 受け取り側の失敗で接続を落とさない
          }
        });
        const rest = this.initialRemainder;
        this.initialRemainder = null;
        if (rest && rest.length > 0) parser.push(rest);
        socket.on('data', (chunk: Buffer) => parser.push(chunk));
      } else {
        this.initialRemainder = null;
        socket.on('data', () => undefined);
      }
      socket.on('close', () => {
        if (this.connected && !this.disconnecting) {
          this.handleUnexpectedDisconnect('UHID 制御ソケットが切断されました');
        }
      });
      socket.on('error', (err) => {
        if (this.connected && !this.disconnecting) {
          this.handleUnexpectedDisconnect(`UHID 制御ソケットエラー: ${err.message}`);
        }
      });

      // 6. UHID 仮想マウス & キーボードを登録（クリップボード監視だけのときは登録しない）
      if (this.createUhidDevices) {
        this.writePacket(
          encodeUhidCreate(UHID_MOUSE_ID, 0x046d, 0xc001, 'LinkFlow Mouse', HID_MOUSE_REPORT_DESC)
        );
        this.writePacket(
          encodeUhidCreate(
            UHID_KEYBOARD_ID,
            0x046d,
            0xc002,
            'LinkFlow Keyboard',
            HID_KEYBOARD_REPORT_DESC
          )
        );

        // Android InputReader に仮想 HID デバイスが登録完了するまで軽く待機
        await new Promise((resolve) => setTimeout(resolve, 250));
      }

      this.buttonsMask = 0;
      this.keyboardState.reset();
      this.connected = true;
      return this.getDisplaySize();
    } catch (err) {
      await this.disconnect();
      throw err;
    }
  }

  private async waitForControlSocket(
    port: number,
    hasExited: () => boolean,
    getStderr: () => string
  ): Promise<UhidSocketLike> {
    const maxAttempts = 40;
    for (let attempt = 0; attempt < maxAttempts; attempt++) {
      if (hasExited()) {
        const stderr = getStderr();
        throw new Error(
          stderr
            ? `scrcpy-server 起動に失敗しました: ${stderr.slice(0, 300)}`
            : 'scrcpy-server が接続前に終了しました'
        );
      }

      try {
        const socket = await this.tryHandshakeOnce(port, 450);
        if (socket) {
          return socket;
        }
      } catch {
        // 接続待機中
      }

      await new Promise((resolve) => setTimeout(resolve, 120));
    }

    const stderr = getStderr();
    throw new Error(
      stderr
        ? `scrcpy UHID ソケット接続がタイムアウトしました: ${stderr.slice(0, 300)}`
        : 'scrcpy UHID ソケット接続がタイムアウトしました（ワイヤレスデバッグが有効か確認してください）'
    );
  }

  private tryHandshakeOnce(port: number, timeoutMs: number): Promise<UhidSocketLike | null> {
    return new Promise((resolve) => {
      const socket = this.socketFactory(port, '127.0.0.1');
      let settled = false;

      const finish = (result: UhidSocketLike | null) => {
        if (settled) return;
        settled = true;
        clearTimeout(timer);
        if (!result) {
          try {
            socket.destroy();
          } catch {
            // ignore
          }
        }
        resolve(result);
      };

      const timer = setTimeout(() => finish(null), timeoutMs);

      const onInitialData = (chunk: Buffer) => {
        if (settled) return;
        if (chunk.length >= 1) {
          // dummy byte (先頭 1 バイト) の後ろに DeviceMessage が続いていたら取っておく
          this.initialRemainder = chunk.length > 1 ? Buffer.from(chunk.subarray(1)) : null;
          finish(socket);
        }
      };

      socket.on('data', onInitialData);
      socket.once('error', () => finish(null));
      socket.once('close', () => finish(null));
    });
  }

  private handleUnexpectedDisconnect(reason: string): void {
    this.connected = false;
    this.buttonsMask = 0;
    this.keyboardState.reset();
    void this.cleanupResources().then(() => {
      this.onDisconnected?.(reason);
    });
  }

  private writePacket(packet: Buffer): void {
    if (!this.controlSocket || !this.controlSocket.writable) return;
    try {
      this.controlSocket.write(packet);
    } catch {
      // 書き込み失敗時はソケット側 close/error ハンドラで処理
    }
  }

  sendMouseDelta(dx: number, dy: number): void {
    if (!this.connected) return;
    const reports = buildMouseReports(this.buttonsMask, dx, dy, 0, 0);
    for (const report of reports) {
      this.writePacket(encodeUhidInput(UHID_MOUSE_ID, report));
    }
  }

  setMouseButton(button: UhidMouseButton, down: boolean): void {
    if (!this.connected) return;
    const bit = MOUSE_BUTTON_BITS[button];
    const nextMask = down ? this.buttonsMask | bit : this.buttonsMask & ~bit;
    if (nextMask === this.buttonsMask) return;
    this.buttonsMask = nextMask;
    const reports = buildMouseReports(this.buttonsMask, 0, 0, 0, 0);
    for (const report of reports) {
      this.writePacket(encodeUhidInput(UHID_MOUSE_ID, report));
    }
  }

  sendMouseWheel(vSteps: number, hSteps: number): void {
    if (!this.connected) return;
    if (vSteps === 0 && hSteps === 0) return;
    const reports = buildMouseReports(this.buttonsMask, 0, 0, vSteps, hSteps);
    for (const report of reports) {
      this.writePacket(encodeUhidInput(UHID_MOUSE_ID, report));
    }
  }

  sendKey(vkCode: number, down: boolean, scanCode?: number, isExtended?: boolean): void {
    if (!this.connected) return;
    const report = this.keyboardState.applyKey(vkCode, down, scanCode, isExtended);
    if (report) {
      this.writePacket(encodeUhidInput(UHID_KEYBOARD_ID, report));
    }
  }

  sendAndroidKeycode(keycode: number): void {
    if (!this.connected) return;
    this.writePacket(encodeInjectKeycode(0, keycode, 0, 0));
    this.writePacket(encodeInjectKeycode(1, keycode, 0, 0));
  }

  releaseAllInputs(): void {
    if (!this.connected) {
      this.buttonsMask = 0;
      this.keyboardState.reset();
      return;
    }
    if (this.buttonsMask !== 0) {
      this.buttonsMask = 0;
      const zeroMouse = buildMouseReports(0, 0, 0, 0, 0);
      for (const report of zeroMouse) {
        this.writePacket(encodeUhidInput(UHID_MOUSE_ID, report));
      }
    }
    const zeroKey = this.keyboardState.reset();
    this.writePacket(encodeUhidInput(UHID_KEYBOARD_ID, zeroKey));
  }

  async disconnect(): Promise<void> {
    this.disconnecting = true;
    if (this.createUhidDevices && this.connected && this.controlSocket && this.controlSocket.writable) {
      this.releaseAllInputs();
      this.writePacket(encodeUhidDestroy(UHID_MOUSE_ID));
      this.writePacket(encodeUhidDestroy(UHID_KEYBOARD_ID));
    }
    this.connected = false;
    await this.cleanupResources();
  }

  private async cleanupResources(): Promise<void> {
    const sock = this.controlSocket;
    this.controlSocket = null;
    if (sock) {
      try {
        sock.end();
        sock.destroy();
      } catch {
        // ignore
      }
    }

    const proc = this.serverProcess;
    this.serverProcess = null;
    if (proc && !proc.killed) {
      try {
        proc.kill();
      } catch {
        // ignore
      }
    }

    const port = this.localPort;
    this.localPort = null;
    if (port !== null) {
      try {
        await this.execRunner(
          this.adbCommand,
          ['-s', this.serial, 'forward', '--remove', `tcp:${port}`],
          3000
        );
      } catch {
        // forward 解除失敗は無視
      }
    }
  }
}
