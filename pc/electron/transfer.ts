import fs from 'node:fs';
import path from 'node:path';
import { sanitizeFileName } from './protocol';
import type { TransferKind } from './protocol';
import type { AppSettings } from './types';

export interface ReceiveFileInput {
  transferId: string;
  rawFileName: string;
  mimeType: string;
  kind: TransferKind;
  data: Buffer;
  now?: Date;
}

export interface ReceiveFileResult {
  transferId: string;
  savedPath: string;
  copiedToClipboard: boolean;
}

export interface TransferPlatformHooks {
  copyImageToClipboard?: (filePath: string) => boolean;
  showNotification?: (title: string, body: string, onClickPath: string) => void;
}

function defaultCopyImageToClipboard(filePath: string): boolean {
  try {
    if (!process.versions?.electron) return false;
    // eslint-disable-next-line @typescript-eslint/no-var-requires
    const { clipboard, nativeImage } = require('electron') as {
      clipboard: { writeImage(img: unknown): void };
      nativeImage: { createFromPath(p: string): { isEmpty(): boolean } };
    };
    const img = nativeImage.createFromPath(filePath);
    if (img.isEmpty()) return false;
    clipboard.writeImage(img);
    return true;
  } catch {
    return false;
  }
}

export function defaultShowNotification(title: string, body: string, onClickPath: string): void {
  try {
    if (!process.versions?.electron) return;
    // eslint-disable-next-line @typescript-eslint/no-var-requires
    const { Notification, shell } = require('electron') as {
      Notification: {
        isSupported(): boolean;
        new (opts: { title: string; body: string }): {
          on(event: 'click', listener: () => void): void;
          show(): void;
        };
      };
      shell: { showItemInFolder(fullPath: string): void };
    };
    if (!Notification.isSupported()) return;
    const notif = new Notification({ title, body });
    notif.on('click', () => {
      shell.showItemInFolder(onClickPath);
    });
    notif.show();
  } catch {
    // Electron 外または通知失敗時は無視
  }
}

/**
 * 日時を YYYYMMDD_HHmmss 形式へフォーマットする。
 */
export function formatTimestampPrefix(date: Date): string {
  const pad = (n: number) => String(n).padStart(2, '0');
  const yyyy = date.getFullYear();
  const mm = pad(date.getMonth() + 1);
  const dd = pad(date.getDate());
  const hh = pad(date.getHours());
  const mi = pad(date.getMinutes());
  const ss = pad(date.getSeconds());
  return `${yyyy}${mm}${dd}_${hh}${mi}${ss}`;
}

/**
 * 既存ファイルと衝突しない一意な保存先パスを解決する。
 */
function resolveUniqueTargetPath(dir: string, fileName: string): string {
  const baseDir = path.resolve(dir);
  let candidate = path.resolve(baseDir, fileName);
  if (!candidate.startsWith(baseDir + path.sep) && candidate !== baseDir) {
    throw new Error('保存先パスがベースディレクトリ外を指しています。');
  }

  if (!fs.existsSync(candidate)) {
    return candidate;
  }

  const ext = path.extname(fileName);
  const stem = ext ? fileName.slice(0, -ext.length) : fileName;
  let counter = 1;
  while (fs.existsSync(candidate)) {
    candidate = path.resolve(baseDir, `${stem}_${counter}${ext}`);
    counter += 1;
  }
  return candidate;
}

/**
 * 受信ファイルが画像としてクリップボードコピー対象か判定する。
 */
export function isImageTransfer(kind: TransferKind, mimeType: string, fileName: string): boolean {
  if (kind === 'photo') return true;
  if (mimeType.toLowerCase().startsWith('image/')) return true;
  return /\.(png|jpe?g|webp|gif|bmp)$/i.test(fileName);
}

/**
 * 受信ファイルをディスクへ保存し、必要に応じてクリップボードコピーとデスクトップ通知を行う。
 */
export class TransferManager {
  private readonly getSettings: () => AppSettings;
  private readonly hooks: Required<TransferPlatformHooks>;

  constructor(getSettings: () => AppSettings, hooks: TransferPlatformHooks = {}) {
    this.getSettings = getSettings;
    this.hooks = {
      copyImageToClipboard: hooks.copyImageToClipboard ?? defaultCopyImageToClipboard,
      showNotification: hooks.showNotification ?? defaultShowNotification
    };
  }

  saveReceivedFile(input: ReceiveFileInput): ReceiveFileResult {
    const settings = this.getSettings();
    const safeName = sanitizeFileName(input.rawFileName);
    const now = input.now ?? new Date();

    const isPhoto = input.kind === 'photo';
    const targetDir = isPhoto ? settings.photosDir : settings.downloadsDir;
    fs.mkdirSync(targetDir, { recursive: true });

    const finalName = isPhoto ? `${formatTimestampPrefix(now)}_${safeName}` : safeName;
    const savedPath = resolveUniqueTargetPath(targetDir, finalName);

    fs.writeFileSync(savedPath, input.data);

    let copiedToClipboard = false;
    if (settings.autoCopyReceivedImages && isImageTransfer(input.kind, input.mimeType, safeName)) {
      copiedToClipboard = this.hooks.copyImageToClipboard(savedPath);
    }

    const title = isPhoto ? 'スマホから写真を受信しました' : 'スマホからファイルを受信しました';
    const body = copiedToClipboard
      ? `${path.basename(savedPath)}（クリップボードにコピー済み・クリックで開く）`
      : `${path.basename(savedPath)}（クリックで保存フォルダを開く）`;
    this.hooks.showNotification(title, body, savedPath);

    return {
      transferId: input.transferId,
      savedPath,
      copiedToClipboard
    };
  }
}
