import path from 'node:path';

/**
 * 開くとプログラムとして動いてしまう形式（Windows）。
 * スマホから届いたファイルを「開く」とき、これらは実行せずにフォルダで場所を示すだけにする。
 */
const RUNNABLE_EXTENSIONS = new Set([
  '.exe', '.com', '.scr', '.pif', '.msi', '.msp', '.msc', '.cpl',
  '.bat', '.cmd', '.ps1', '.psm1', '.vbs', '.vbe', '.js', '.jse', '.wsf', '.wsh', '.hta',
  '.lnk', '.url', '.reg', '.jar', '.appref-ms', '.application', '.gadget', '.inf', '.sct', '.chm', '.settingcontent-ms'
]);

/** 開くと動いてしまう形式なら true（大文字小文字は区別しない） */
export function isRunnableFile(filePath: string): boolean {
  return RUNNABLE_EXTENSIONS.has(path.extname(filePath).toLowerCase());
}
