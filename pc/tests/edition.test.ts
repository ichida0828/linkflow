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
  getSettingsKeys,
  isPageLockedWhenUnpaired,
  isSettingsKeyAvailable,
  navLabel,
  PAGE_TITLES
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
      findPhoneInTransferTab: false,
      selfUpdate: true
    });
    expect(getEditionFeatures('store')).toEqual({
      betaFeatures: false,
      phoneControlTab: false,
      findPhoneInTransferTab: true,
      selfUpdate: false
    });
  });
});

describe('版の分け方: タブと設定の表示切り替え', () => {
  it('Git 版のタブは 送る・受け取る・操作する（設定は下に別置き）', () => {
    expect(getNavItems(getEditionFeatures('git')).map((i) => [i.key, i.label, i.icon])).toEqual([
      ['send', '送る', 'send'],
      ['receive', '受け取る', 'recv'],
      ['control', '操作する', 'touch']
    ]);
    expect(PAGE_TITLES.settings).toBe('設定');
  });

  it('Store 版のタブは 送る・受け取る だけで「操作する」が無い', () => {
    const labels = getNavItems(getEditionFeatures('store')).map((i) => i.label);
    expect(labels).toEqual(['送る', '受け取る']);
    expect(labels).not.toContain('操作する');
  });

  it('未ペアリングでは「受け取る」「操作する」が使えず、名前に理由が付く', () => {
    const items = getNavItems(getEditionFeatures('git'));
    const byKey = Object.fromEntries(items.map((i) => [i.key, i]));
    expect(isPageLockedWhenUnpaired('send')).toBe(false);
    expect(isPageLockedWhenUnpaired('receive')).toBe(true);
    expect(isPageLockedWhenUnpaired('control')).toBe(true);
    expect(isPageLockedWhenUnpaired('settings')).toBe(false);
    expect(navLabel(byKey.receive, { paired: false })).toBe('受け取る（スマホとつなぐと使えます）');
    expect(navLabel(byKey.control, { paired: false })).toBe('操作する（スマホとつなぐと使えます）');
    expect(navLabel(byKey.send, { paired: false })).toBe('送る');
  });

  it('「受け取る」には新着の件数が名前に付く（件数 0 なら付けない）', () => {
    const receive = getNavItems(getEditionFeatures('git')).find((i) => i.key === 'receive')!;
    expect(navLabel(receive, { paired: true, badge: 6 })).toBe('受け取る（新着 6 件）');
    expect(navLabel(receive, { paired: true, badge: 0 })).toBe('受け取る');
  });

  it('Git 版の設定の項目は 端末・送受信・通知・エッジドロップ・操作・アプリ', () => {
    expect(getSettingsKeys(getEditionFeatures('git'))).toEqual([
      'devices',
      'transfer',
      'notify',
      'quick',
      'control',
      'app'
    ]);
  });

  it('Store 版の設定には β版の項目「操作」が無い', () => {
    const keys = getSettingsKeys(getEditionFeatures('store'));
    expect(keys).toEqual(['devices', 'transfer', 'notify', 'quick', 'app']);
    for (const beta of BETA_SETTINGS_KEYS) {
      expect(keys).not.toContain(beta);
      expect(isSettingsKeyAvailable(beta, getEditionFeatures('store'))).toBe(false);
      expect(isSettingsKeyAvailable(beta, getEditionFeatures('git'))).toBe(true);
    }
    expect(BETA_SETTINGS_KEYS).toEqual(['control']);
  });
});
