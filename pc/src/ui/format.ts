import type { TransportType } from '../../electron/protocol';

/** 経路の種類（接続チップ・ポップオーバー用） */
export type RouteKey = 'lan' | 'tethering' | 'p2p' | 'relay' | 'none' | 'connecting' | 'other';

export interface RouteInfo {
  key: RouteKey;
  short: string;
  color: string;
  soft: string;
  path: string;
}

/** 経路ごとの表示。色は styles.css の変数。 */
export function describeRoute(connected: boolean, transport: TransportType | null): RouteInfo {
  if (!connected) {
    return {
      key: 'none',
      short: '未接続',
      color: 'var(--r-none)',
      soft: 'var(--r-none-soft)',
      path: 'LAN → テザリング → P2P / クラウド中継 の順に探しています'
    };
  }
  switch (transport) {
    case 'lan':
      return {
        key: 'lan',
        short: 'LAN',
        color: 'var(--r-lan)',
        soft: 'var(--r-lan-soft)',
        path: '同じ Wi-Fi（mDNS で発見）'
      };
    case 'tethering':
      return {
        key: 'tethering',
        short: 'テザリング',
        color: 'var(--r-tether)',
        soft: 'var(--r-tether-soft)',
        path: 'スマートフォンのテザリングに PC が直結'
      };
    case 'p2p':
      return {
        key: 'p2p',
        short: 'P2P',
        color: 'var(--r-p2p)',
        soft: 'var(--r-p2p-soft)',
        path: 'P2P（外出先の直接接続。クラウド中継は待機中）'
      };
    case 'relay':
      return {
        key: 'relay',
        short: 'クラウド中継',
        color: 'var(--r-ts)',
        soft: 'var(--r-ts-soft)',
        path: 'E2E 暗号化クラウド中継（外出先）'
      };
    default:
      return {
        key: 'other',
        short: '接続中',
        color: 'var(--r-lan)',
        soft: 'var(--r-lan-soft)',
        path: '経路を確認中'
      };
  }
}

/**
 * 端末の接続状態から経路の表示を決める。
 * 呼びかけ（knock）に応答があるだけで常時接続が無いときは、経路名を出さず「接続中…」にする。
 */
export function describeConnection(connection: {
  wsConnected: boolean;
  androidReachable: boolean;
  transport: TransportType | null;
}): RouteInfo {
  if (!connection.wsConnected && connection.androidReachable) {
    return {
      key: 'connecting',
      short: '接続中…',
      color: 'var(--r-none)',
      soft: 'var(--r-none-soft)',
      path: 'スマートフォンは見つかりました。接続の完了を待っています'
    };
  }
  return describeRoute(connection.wsConnected, connection.transport);
}

const HOTKEY_NAMES: Record<string, string> = {
  commandorcontrol: 'Ctrl',
  cmdorctrl: 'Ctrl',
  control: 'Ctrl',
  ctrl: 'Ctrl',
  command: 'Win',
  cmd: 'Win',
  super: 'Win',
  meta: 'Win',
  alt: 'Alt',
  option: 'Alt',
  shift: 'Shift',
  right: '→',
  left: '←',
  up: '↑',
  down: '↓'
};

/** Electron のアクセラレータ文字列（CommandOrControl+Alt+Right）を表示用のキー名の並びにする */
export function hotkeyParts(hotkey: string): string[] {
  return hotkey
    .split('+')
    .map((p) => p.trim())
    .filter((p) => p.length > 0)
    .map((p) => HOTKEY_NAMES[p.toLowerCase()] ?? p);
}

/** 「Ctrl + Alt + →」のような 1 行の表示 */
export function formatHotkey(hotkey: string): string {
  return hotkeyParts(hotkey).join(' + ');
}

/** 時刻表示（時:分） */
export function formatClock(ts: number): string {
  return new Date(ts).toLocaleTimeString('ja-JP', { hour: '2-digit', minute: '2-digit' });
}

/** 残り時間（ミリ秒）を「4:32」の形にする。0 未満は 0:00 */
export function formatCountdown(remainingMs: number): string {
  const total = Math.max(0, Math.ceil(remainingMs / 1000));
  const m = Math.floor(total / 60);
  const sec = total % 60;
  return `${m}:${String(sec).padStart(2, '0')}`;
}
