import path from 'node:path';
import { describe, expect, it } from 'vitest';
import {
  DEFAULT_EDITION,
  getBuildOutputDirs,
  getEditionFeatures,
  normalizeEdition,
  resolveRendererDirName
} from '../electron/edition';
import { EDITION_FILE_NAME, resolveEdition } from '../electron/editionRuntime';
import {
  BETA_SETTINGS_KEYS,
  getNavItems,
  getSettingsLayout,
  isSettingsKeyAvailable
} from '../src/navigation';

describe('版の分け方: 版の判定', () => {
  it('store 以外（未設定・不正な値）はすべて Git 版になる', () => {
    expect(DEFAULT_EDITION).toBe('git');
    expect(normalizeEdition(undefined)).toBe('git');
    expect(normalizeEdition('')).toBe('git');
    expect(normalizeEdition('git')).toBe('git');
    expect(normalizeEdition('something-else')).toBe('git');
    expect(normalizeEdition('store')).toBe('store');
    expect(normalizeEdition(' STORE ')).toBe('store');
  });

  it('環境変数 → ビルド時の edition.json → 既定（git）の順で版を決める', () => {
    const baseDir = path.join('C:', 'app', 'dist-electron-store');
    const reader = (contents: string | null) => (filePath: string) => {
      expect(filePath).toBe(path.join(baseDir, EDITION_FILE_NAME));
      return contents;
    };
    expect(resolveEdition({ env: {}, baseDir, readFile: reader(null) })).toBe('git');
    expect(resolveEdition({ env: {}, baseDir, readFile: reader('{"edition":"store"}') })).toBe('store');
    expect(resolveEdition({ env: {}, baseDir, readFile: reader('{"edition":"git"}') })).toBe('git');
    // 壊れた版ファイルは既定にフォールバック
    expect(resolveEdition({ env: {}, baseDir, readFile: reader('not json') })).toBe('git');
    // 環境変数が優先
    expect(
      resolveEdition({
        env: { LINKFLOW_EDITION: 'store' },
        baseDir,
        readFile: reader('{"edition":"git"}')
      })
    ).toBe('store');
    expect(
      resolveEdition({
        env: { LINKFLOW_EDITION: 'git' },
        baseDir,
        readFile: reader('{"edition":"store"}')
      })
    ).toBe('git');
  });

  it('Store 版は Git 版の出力先（dist / dist-electron）を上書きしない', () => {
    expect(getBuildOutputDirs('git')).toEqual({ renderer: 'dist', electron: 'dist-electron' });
    expect(getBuildOutputDirs('store')).toEqual({
      renderer: 'dist-store',
      electron: 'dist-electron-store'
    });
    expect(resolveRendererDirName('dist-electron')).toBe('dist');
    expect(resolveRendererDirName('dist-electron-store')).toBe('dist-store');
    // 開発時（tsc 以外で動かしたとき）なども Git 版の画面フォルダになる
    expect(resolveRendererDirName('electron')).toBe('dist');
  });
});

describe('版の分け方: 機能の有無', () => {
  it('Git 版は β版機能あり、Store 版はなし（スマホを鳴らすは送信タブへ）', () => {
    expect(getEditionFeatures('git')).toEqual({
      betaFeatures: true,
      phoneControlTab: true,
      findPhoneInTransferTab: false
    });
    expect(getEditionFeatures('store')).toEqual({
      betaFeatures: false,
      phoneControlTab: false,
      findPhoneInTransferTab: true
    });
  });
});

describe('版の分け方: タブと設定の表示切り替え', () => {
  it('Git 版のタブは今と同じ（送信・写真・クリップボードと通知・スマホ操作）', () => {
    expect(getNavItems(getEditionFeatures('git')).map((i) => [i.key, i.label, i.icon])).toEqual([
      ['transfer', '送信', 'send'],
      ['photos', '写真', 'photos'],
      ['clipboard', 'クリップボードと通知', 'clip'],
      ['phone', 'スマホ操作', 'phone']
    ]);
  });

  it('Store 版のタブは 送信・写真・クリップボードと通知 に「スマホ操作」が無く、設定は別に出る', () => {
    const labels = getNavItems(getEditionFeatures('store')).map((i) => i.label);
    expect(labels).toEqual(['送信', '写真', 'クリップボードと通知']);
    expect(labels).not.toContain('スマホ操作');
  });

  it('Git 版の設定の並びは今と同じ', () => {
    expect(getSettingsLayout(getEditionFeatures('git'))).toEqual([
      { title: '接続', keys: ['pair', 'conn'] },
      { title: 'ファイル・写真', keys: ['folder', 'metered', 'apk'] },
      { title: 'クリップボード・通知', keys: ['clip'] },
      { title: 'スマホ操作', keys: ['cursor', 'mirror', 'adb', 'power'] },
      { title: 'デスクトップ', keys: ['edge', 'key', 'start'] }
    ]);
  });

  it('Store 版の設定には β版の項目（APK の自動インストール・シームレスカーソル・画面ミラー・ワイヤレス ADB）が無い', () => {
    const store = getSettingsLayout(getEditionFeatures('store'));
    const allKeys = store.flatMap((g) => g.keys);
    for (const beta of ['apk', 'cursor', 'mirror', 'adb'] as const) {
      expect(allKeys).not.toContain(beta);
      expect(BETA_SETTINGS_KEYS).toContain(beta);
      expect(isSettingsKeyAvailable(beta, getEditionFeatures('store'))).toBe(false);
      expect(isSettingsKeyAvailable(beta, getEditionFeatures('git'))).toBe(true);
    }
    // β版でない項目は残る（リモート電源操作もここに残る）
    expect(allKeys).toEqual(['pair', 'conn', 'folder', 'metered', 'clip', 'power', 'edge', 'key', 'start']);
    expect(store.find((g) => g.keys.includes('power'))?.title).toBe('リモート操作');
    // 空のグループは出さない
    expect(store.every((g) => g.keys.length > 0)).toBe(true);
  });
});
