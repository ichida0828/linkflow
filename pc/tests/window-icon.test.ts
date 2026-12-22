import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import {
  APP_USER_MODEL_ID,
  buildLoginItemSettings,
  buildWindowsAppDetails,
  isPackagedLayout,
  resolveWindowIconPath
} from '../electron/windowIcon';

describe('windowIcon', () => {
  const sampleIcoPath = 'C:\\linkflow\\pc\\assets\\icon.ico';

  it('resolveWindowIconPath は win32 で .ico が存在するときのみパスを返す', () => {
    expect(resolveWindowIconPath('win32', sampleIcoPath, () => true)).toBe(sampleIcoPath);
    expect(resolveWindowIconPath('win32', sampleIcoPath, () => false)).toBeNull();
    expect(resolveWindowIconPath('linux', sampleIcoPath, () => true)).toBeNull();
    expect(resolveWindowIconPath('darwin', sampleIcoPath, () => true)).toBeNull();
  });

  it('buildWindowsAppDetails は未パッケージ時に appRootDir 付きの再起動コマンドを組み立てる', () => {
    const details = buildWindowsAppDetails({
      platform: 'win32',
      icoPath: sampleIcoPath,
      icoExists: true,
      execPath: 'C:\\linkflow\\pc\\node_modules\\electron\\dist\\electron.exe',
      appRootDir: 'C:\\linkflow\\pc',
      isPackaged: false
    });

    expect(details).toEqual({
      appId: APP_USER_MODEL_ID,
      appIconPath: sampleIcoPath,
      appIconIndex: 0,
      relaunchCommand:
        '"C:\\linkflow\\pc\\node_modules\\electron\\dist\\electron.exe" "C:\\linkflow\\pc"',
      relaunchDisplayName: 'LinkFlow'
    });
  });

  it('buildWindowsAppDetails はパッケージ済み時は実行ファイル単体とし、非 win32・.ico 欠損時は null を返す', () => {
    const packaged = buildWindowsAppDetails({
      platform: 'win32',
      icoPath: sampleIcoPath,
      icoExists: true,
      execPath: 'C:\\Program Files\\LinkFlow\\LinkFlow.exe',
      appRootDir: 'C:\\Program Files\\LinkFlow\\resources\\app.asar',
      isPackaged: true
    });
    expect(packaged?.relaunchCommand).toBe('"C:\\Program Files\\LinkFlow\\LinkFlow.exe"');
    // .ico は app.asar の中で Windows から読めないので、実行ファイルのアイコンを使う
    expect(packaged?.appIconPath).toBe('C:\\Program Files\\LinkFlow\\LinkFlow.exe');

    expect(
      buildWindowsAppDetails({
        platform: 'win32',
        icoPath: sampleIcoPath,
        icoExists: false,
        execPath: 'electron.exe',
        appRootDir: 'C:\\linkflow\\pc',
        isPackaged: false
      })
    ).toBeNull();

    expect(
      buildWindowsAppDetails({
        platform: 'darwin',
        icoPath: sampleIcoPath,
        icoExists: true,
        execPath: 'Electron',
        appRootDir: '/app',
        isPackaged: false
      })
    ).toBeNull();
  });

  it('実ファイル pc/assets/icon.ico がマルチ解像度 ICO ヘッダーで存在する', () => {
    const actualIcoPath = path.resolve(__dirname, '..', 'assets', 'icon.ico');
    expect(fs.existsSync(actualIcoPath)).toBe(true);

    const buf = fs.readFileSync(actualIcoPath);
    expect(buf.length).toBeGreaterThan(6 + 16 * 4);
    expect(buf.readUInt16LE(0)).toBe(0); // Reserved
    expect(buf.readUInt16LE(2)).toBe(1); // Type: 1 (ICO)
    expect(buf.readUInt16LE(4)).toBeGreaterThanOrEqual(4); // 画像数
  });

  it('buildLoginItemSettings は未パッケージ時に実行ファイルとアプリのフォルダを渡す', () => {
    expect(
      buildLoginItemSettings({
        openAtLogin: true,
        execPath: 'C:\linkflow\pc\node_modules\electron\dist\LinkFlow.exe',
        appRootDir: 'C:\linkflow\pc',
        isPackaged: false
      })
    ).toEqual({
      openAtLogin: true,
      path: 'C:\linkflow\pc\node_modules\electron\dist\LinkFlow.exe',
      args: ['C:\linkflow\pc']
    });
  });

  it('buildLoginItemSettings はパッケージ版では openAtLogin だけを渡す', () => {
    expect(
      buildLoginItemSettings({ openAtLogin: false, execPath: 'C:\a.exe', appRootDir: 'C:\a', isPackaged: true })
    ).toEqual({ openAtLogin: false });
  });

  it('isPackagedLayout は名前を変えた実行ファイルでもアプリのフォルダの位置で判定する', () => {
    const dist = path.join('C:', 'linkflow', 'pc', 'node_modules', 'electron', 'dist');
    expect(isPackagedLayout(path.join(dist, 'LinkFlow.exe'), path.join('C:', 'linkflow', 'pc'))).toBe(false);
    expect(isPackagedLayout(path.join(dist, 'electron.exe'), path.join('C:', 'linkflow', 'pc'))).toBe(false);
    const installed = path.join('C:', 'Program Files', 'LinkFlow');
    expect(isPackagedLayout(path.join(installed, 'LinkFlow.exe'), path.join(installed, 'resources', 'app.asar'))).toBe(true);
    expect(isPackagedLayout(path.join(installed, 'LinkFlow.exe'), path.join(installed, 'resources', 'app'))).toBe(true);
  });
});
