export const APP_USER_MODEL_ID = 'com.linkflow.pc';

export interface WindowsAppDetailsOptions {
  appId: string;
  appIconPath: string;
  appIconIndex: number;
  relaunchCommand: string;
  relaunchDisplayName: string;
}

/**
 * Windows 環境でマルチ解像度 `.ico` ファイルが存在する場合はそのパスを返し、
 * それ以外の環境・欠損時は `null` を返して PNG フォールバックに委ねる。
 */
export function resolveWindowIconPath(
  platform: NodeJS.Platform,
  icoPath: string,
  fileExists: (targetPath: string) => boolean
): string | null {
  if (platform !== 'win32') return null;
  return fileExists(icoPath) ? icoPath : null;
}

/**
 * Windows タスクバーが未パッケージの `electron.exe` と混同せず
 * LinkFlow 固有のアイコン・AppUserModelID・再起動コマンドを表示するための
 * `win.setAppDetails(...)` 引数を組み立てる。
 */
export function buildWindowsAppDetails(params: {
  platform: NodeJS.Platform;
  icoPath: string;
  icoExists: boolean;
  execPath: string;
  appRootDir: string;
  isPackaged: boolean;
  appId?: string;
  displayName?: string;
}): WindowsAppDetailsOptions | null {
  if (params.platform !== 'win32' || !params.icoExists) {
    return null;
  }

  const relaunchCommand = params.isPackaged
    ? `"${params.execPath}"`
    : `"${params.execPath}" "${params.appRootDir}"`;

  return {
    appId: params.appId ?? APP_USER_MODEL_ID,
    appIconPath: params.icoPath,
    appIconIndex: 0,
    relaunchCommand,
    relaunchDisplayName: params.displayName ?? 'LinkFlow'
  };
}
