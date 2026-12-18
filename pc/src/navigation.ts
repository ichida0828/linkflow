import type { EditionFeatures } from '../electron/edition';
import type { IconName } from './ui/Icon';

/** メイン画面のページ種別 */
export type PageKey = 'transfer' | 'photos' | 'clipboard' | 'phone' | 'settings';

/** 設定の詳細画面の種類 */
export type SettingsKey =
  | 'pair'
  | 'conn'
  | 'folder'
  | 'metered'
  | 'apk'
  | 'clip'
  | 'cursor'
  | 'mirror'
  | 'adb'
  | 'power'
  | 'edge'
  | 'key'
  | 'start'
  | 'feedback';

export interface NavItem {
  key: Exclude<PageKey, 'settings'>;
  label: string;
  icon: IconName;
}

/** 左のナビに並べるページ。Store 版では「スマホ操作」タブを出さない */
export function getNavItems(features: EditionFeatures): NavItem[] {
  const items: NavItem[] = [
    { key: 'transfer', label: '送信', icon: 'send' },
    { key: 'photos', label: '写真', icon: 'photos' },
    { key: 'clipboard', label: 'クリップボードと通知', icon: 'clip' }
  ];
  if (features.phoneControlTab) {
    items.push({ key: 'phone', label: 'スマホ操作', icon: 'phone' });
  }
  return items;
}

/** β版の設定項目（Store 版では出さない）: APK の自動インストール・シームレスカーソル・画面ミラー・ワイヤレス ADB */
export const BETA_SETTINGS_KEYS: readonly SettingsKey[] = ['apk', 'cursor', 'mirror', 'adb'];

export function isSettingsKeyAvailable(key: SettingsKey, features: EditionFeatures): boolean {
  return features.betaFeatures || !BETA_SETTINGS_KEYS.includes(key);
}

export interface SettingsGroupLayout {
  title: string;
  keys: SettingsKey[];
}

/** 設定の一覧のグループ構成。Store 版では β版の項目を外し、残る項目だけのグループにする */
export function getSettingsLayout(features: EditionFeatures): SettingsGroupLayout[] {
  const groups: SettingsGroupLayout[] = [
    { title: '接続', keys: ['pair', 'conn'] },
    { title: 'ファイル・写真', keys: ['folder', 'metered', 'apk'] },
    { title: 'クリップボード・通知', keys: ['clip'] },
    {
      title: features.phoneControlTab ? 'スマホ操作' : 'リモート操作',
      keys: ['cursor', 'mirror', 'adb', 'power']
    },
    { title: 'デスクトップ', keys: ['edge', 'key', 'start'] }
  ];
  return groups
    .map((g) => ({ ...g, keys: g.keys.filter((k) => isSettingsKeyAvailable(k, features)) }))
    .filter((g) => g.keys.length > 0);
}
