import type { EditionFeatures } from '../electron/edition';
import type { IconName } from './ui/Icon';

/** メイン画面のページ種別（左のナビに並ぶ 4 つ） */
export type PageKey = 'send' | 'receive' | 'control' | 'settings';

/** 見出しに出るページ名 */
export const PAGE_TITLES: Record<PageKey, string> = {
  send: '送る',
  receive: '受け取る',
  control: '操作する',
  settings: '設定'
};

/** 設定の項目（左の一覧に並ぶ 6 つ）。操作は Git 版だけ */
export type SettingsKey = 'devices' | 'transfer' | 'notify' | 'quick' | 'control' | 'app';

export const SETTINGS_TITLES: Record<SettingsKey, string> = {
  devices: '端末',
  transfer: '送受信',
  notify: '通知',
  quick: 'エッジドロップ',
  control: '操作',
  app: 'アプリ'
};

export const SETTINGS_ICONS: Record<SettingsKey, IconName> = {
  devices: 'link',
  transfer: 'folder',
  notify: 'bell',
  quick: 'edge',
  control: 'cursor',
  app: 'gear'
};

export interface NavItem {
  key: Exclude<PageKey, 'settings'>;
  label: string;
  icon: IconName;
}

/** 左のナビに並べるページ。Store 版では「操作する」を出さない */
export function getNavItems(features: EditionFeatures): NavItem[] {
  const items: NavItem[] = [
    { key: 'send', label: PAGE_TITLES.send, icon: 'send' },
    { key: 'receive', label: PAGE_TITLES.receive, icon: 'recv' }
  ];
  if (features.phoneControlTab) {
    items.push({ key: 'control', label: PAGE_TITLES.control, icon: 'touch' });
  }
  return items;
}

/** スマホとつながっていないと使えないページ（未ペアリングのときは薄くして押せない） */
export function isPageLockedWhenUnpaired(page: PageKey): boolean {
  return page === 'receive' || page === 'control';
}

/** ナビのボタンに付ける名前（読み上げ・title）。未ペアリングで押せないときは理由を添える */
export function navLabel(item: NavItem, opts: { paired: boolean; badge?: number }): string {
  if (!opts.paired && isPageLockedWhenUnpaired(item.key)) {
    return `${item.label}（スマホとつなぐと使えます）`;
  }
  if (item.key === 'receive' && opts.badge && opts.badge > 0) {
    return `${item.label}（新着 ${opts.badge} 件）`;
  }
  return item.label;
}

/** β版の設定項目（Store 版では出さない）: 操作（シームレスカーソル・画面ミラー・ワイヤレス ADB・APK 自動インストールの一部） */
export const BETA_SETTINGS_KEYS: readonly SettingsKey[] = ['control'];

export function isSettingsKeyAvailable(key: SettingsKey, features: EditionFeatures): boolean {
  return features.betaFeatures || !BETA_SETTINGS_KEYS.includes(key);
}

/** 設定の左の一覧に並べる項目。Store 版では β版の項目（操作）を外す */
export function getSettingsKeys(features: EditionFeatures): SettingsKey[] {
  const all: SettingsKey[] = ['devices', 'transfer', 'notify', 'quick', 'control', 'app'];
  return all.filter((k) => isSettingsKeyAvailable(k, features));
}
