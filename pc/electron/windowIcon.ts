import path from 'node:path';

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
    // パッケージ版の .ico は app.asar の中にあり Windows から読めないので、実行ファイルのアイコンを使う
    appIconPath: params.isPackaged ? params.execPath : params.icoPath,
    appIconIndex: 0,
    relaunchCommand,
    relaunchDisplayName: params.displayName ?? 'LinkFlow'
  };
}

export interface LoginItemSettingsOptions {
  openAtLogin: boolean;
  path?: string;
  args?: string[];
}

/**
 * `app.setLoginItemSettings(...)` の引数を組み立てる。
 * 未パッケージ（electron.exe / LinkFlow.exe + アプリのフォルダ）で動かしているときは、
 * 起動時にアプリのフォルダを渡さないと Electron の既定画面（Electron のアイコン）が開くため、
 * 実行ファイルとアプリのフォルダを明示する。
 */
export function buildLoginItemSettings(params: {
  openAtLogin: boolean;
  execPath: string;
  appRootDir: string;
  isPackaged: boolean;
}): LoginItemSettingsOptions {
  if (params.isPackaged) {
    return { openAtLogin: params.openAtLogin };
  }
  return {
    openAtLogin: params.openAtLogin,
    path: params.execPath,
    args: [params.appRootDir]
  };
}

/**
 * パッケージ版（実行ファイルの隣の resources フォルダにアプリが入っている）かどうか。
 * electron.exe を LinkFlow.exe へ名前を変えて起動すると `app.isPackaged` が true になるため、
 * アプリのフォルダの位置で判定する。
 */
export function isPackagedLayout(execPath: string, appRootDir: string): boolean {
  const resourcesDir = path.join(path.dirname(execPath), 'resources');
  const relative = path.relative(resourcesDir, appRootDir);
  return relative === '' || (!relative.startsWith('..') && !path.isAbsolute(relative));
}
