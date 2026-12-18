import React from 'react';
import type { AppSettings, LinkFlowStateSnapshot } from '../electron/types';
import { FEATURES } from './edition';
import { getSettingsLayout, isSettingsKeyAvailable, type SettingsKey } from './navigation';
import { PairingPanel } from './PairingPanel';
import {
  AdbDetail,
  ApkDetail,
  ClipDetail,
  ConnDetail,
  CursorDetail,
  EdgeDetail,
  FolderDetail,
  KeyDetail,
  METERED_LABELS,
  MeteredDetail,
  MirrorDetail,
  PowerDetail,
  StartDetail,
  TRIGGER_LABELS,
  type PatchFn
} from './settings/SettingsDetails';
import { FeedbackDetail } from './settings/FeedbackDetail';
import { ActionItem } from './settings/SettingsParts';
import { Icon, type IconName } from './ui/Icon';
import { describeRoute, formatHotkey } from './ui/format';
import { useToast } from './ui/Toast';

export type { SettingsKey };

/** 詳細画面の見出し（ヘッダーの大見出しに出る） */
export const SETTINGS_TITLES: Record<SettingsKey, string> = {
  pair: 'ペアリング',
  conn: '接続と診断',
  folder: '保存先フォルダ',
  metered: '従量回線のとき',
  apk: 'APK の自動インストール（β版）',
  clip: 'クリップボードと通知',
  cursor: 'シームレスカーソル（β版）',
  mirror: '画面ミラー（scrcpy・β版）',
  adb: 'ワイヤレス ADB（β版）',
  power: 'リモート電源操作',
  edge: 'エッジドロップ',
  key: 'クイック送信ホットキー',
  start: 'Windows 起動時に開始',
  feedback: 'ご意見を送る'
};

const ROW_ICONS: Record<SettingsKey, IconName> = {
  pair: 'link',
  conn: 'pulse',
  folder: 'folder',
  metered: 'metered',
  apk: 'apk',
  clip: 'clip',
  cursor: 'cursor',
  mirror: 'device',
  adb: 'wifi',
  power: 'power',
  edge: 'edge',
  key: 'key',
  start: 'start',
  feedback: 'send'
};

interface SettingsPanelProps {
  state: LinkFlowStateSnapshot;
  sub: SettingsKey | null;
  onSubChange: (next: SettingsKey | null) => void;
  onStateChange: (snapshot: LinkFlowStateSnapshot) => void;
  onSettingsUpdated: (next: AppSettings) => void;
  onOpenOnboarding: () => void;
}

const onOff = (v: boolean): string => (v ? 'ON' : 'OFF');

export const SettingsPanel: React.FC<SettingsPanelProps> = ({
  state,
  sub,
  onSubChange,
  onStateChange,
  onSettingsUpdated,
  onOpenOnboarding
}) => {
  const { say } = useToast();
  const s = state.settings;

  const patch: PatchFn = async (partial, message = '設定を保存しました') => {
    try {
      const next = await window.linkflow.updateSettings(partial);
      onSettingsUpdated(next);
      if (message) say(message);
    } catch (err) {
      say(err instanceof Error ? err.message : '設定の保存に失敗しました');
    }
  };

  // Store 版では β版の詳細画面を開かせない（古い状態が残っていても一覧へ戻す）
  if (sub && isSettingsKeyAvailable(sub, FEATURES)) {
    const props = { state, patch };
    return (
      <div className="stack-14 narrow">
        {sub === 'pair' && <PairingPanel state={state} onStateChange={onStateChange} />}
        {sub === 'conn' && <ConnDetail {...props} />}
        {sub === 'folder' && <FolderDetail {...props} />}
        {sub === 'metered' && <MeteredDetail {...props} />}
        {sub === 'apk' && <ApkDetail {...props} />}
        {sub === 'clip' && <ClipDetail {...props} />}
        {sub === 'cursor' && <CursorDetail {...props} />}
        {sub === 'mirror' && <MirrorDetail {...props} />}
        {sub === 'adb' && <AdbDetail {...props} />}
        {sub === 'power' && <PowerDetail {...props} />}
        {sub === 'edge' && <EdgeDetail {...props} />}
        {sub === 'key' && <KeyDetail {...props} />}
        {sub === 'start' && <StartDetail {...props} />}
        {sub === 'feedback' && <FeedbackDetail />}
      </div>
    );
  }

  const connected = state.connection.wsConnected || state.connection.androidReachable;
  const route = describeRoute(connected, state.connection.transport);
  const adbCount = state.scrcpyStatus.adbDevices.length;

  // 各項目の右側に出す現在の値
  const rowValues: Record<SettingsKey, string> = {
    pair: state.pairedDevice?.deviceName ?? '未ペアリング',
    conn: route.short,
    folder: '',
    metered: METERED_LABELS[s.meteredSyncMode],
    apk: onOff(s.adbSilentInstall),
    clip: s.privacyMode ? 'プライバシーモード' : `同期 ${onOff(s.clipboardSyncEnabled)}`,
    cursor: s.seamlessCursorEnabled ? TRIGGER_LABELS[s.seamlessCursorTriggerMode] : 'OFF',
    mirror: `音声 ${onOff(s.scrcpyAudioEnabled)}`,
    adb: adbCount > 0 ? `${adbCount} 台接続` : '未接続',
    power: s.allowRemotePowerControl ? '許可' : '許可しない',
    edge: s.edgeDropEnabled ? (s.edgeDropSide === 'right' ? '右端' : '左端') : 'OFF',
    key: s.hotkeyEnabled ? formatHotkey(s.hotkey) : 'OFF',
    start: onOff(s.openAtLogin),
    feedback: ''
  };
  // Store 版では β版の項目（APK の自動インストール・シームレスカーソル・画面ミラー・ワイヤレス ADB）を出さない
  const groups = getSettingsLayout(FEATURES).map((g) => ({
    title: g.title,
    rows: g.keys.map((key): [SettingsKey, string] => [key, rowValues[key]])
  }));

  return (
    <div className="stack narrow" style={{ gap: 18 }}>
      {groups.map((g) => (
        <section key={g.title} style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
          <h2 className="group-title">{g.title}</h2>
          <div className="list">
            {g.rows.map(([key, value]) => (
              <button key={key} type="button" className="set-row" onClick={() => onSubChange(key)}>
                <span className="set-row-icon">
                  <Icon name={ROW_ICONS[key]} size={18} strokeWidth={1.9} />
                </span>
                <span className="set-row-label">{SETTINGS_TITLES[key]}</span>
                {value && <span className="set-row-value">{value}</span>}
                <Icon name="chevron" size={16} color="var(--mute)" />
              </button>
            ))}
          </div>
        </section>
      ))}
      <section style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
        <h2 className="group-title">ヘルプ</h2>
        <div className="list">
          <ActionItem
            label="使い方ガイド"
            desc="LinkFlow の使い方をもう一度見られます"
            buttonLabel="開く"
            onClick={onOpenOnboarding}
          />
          <ActionItem
            label="ご意見を送る"
            desc="不具合・ご要望を開発者に送れます"
            buttonLabel="開く"
            onClick={() => onSubChange('feedback')}
          />
        </div>
      </section>
    </div>
  );
};
