import React, { useState } from 'react';
import type { AppSettings, LinkFlowStateSnapshot } from '../electron/types';
import { FEATURES } from './edition';
import {
  getSettingsKeys,
  isSettingsKeyAvailable,
  SETTINGS_ICONS,
  SETTINGS_TITLES,
  type SettingsKey
} from './navigation';
import { DevicesSection } from './settings/DevicesSection';
import { FeedbackDetail } from './settings/FeedbackDetail';
import {
  AdbDetail,
  ApkDetail,
  ClipDetail,
  CursorDetail,
  EdgeDetail,
  FolderDetail,
  KeyDetail,
  MeteredDetail,
  MirrorDetail,
  PowerDetail,
  SendToPhoneDetail,
  StartDetail,
  type PatchFn
} from './settings/SettingsDetails';
import { ActionItem, SetCard } from './settings/SettingsParts';
import { Icon } from './ui/Icon';
import { useToast } from './ui/Toast';

export type { SettingsKey };

interface SettingsPanelProps {
  state: LinkFlowStateSnapshot;
  section: SettingsKey;
  onSectionChange: (next: SettingsKey) => void;
  onStateChange: (snapshot: LinkFlowStateSnapshot) => void;
  onSettingsUpdated: (next: AppSettings) => void;
  onOpenOnboarding: () => void;
  onAddDevice: () => void;
}

const onOff = (v: boolean): string => (v ? 'オン' : 'オフ');

/** 中身の小見出し */
const Group: React.FC<{ title: string; children: React.ReactNode }> = ({ title, children }) => (
  <section className="stack" style={{ gap: 8 }}>
    <h3 className="group-title">{title}</h3>
    {children}
  </section>
);

/** 設定。左に項目の一覧、右に選んだ項目の中身 */
export const SettingsPanel: React.FC<SettingsPanelProps> = ({
  state,
  section,
  onSectionChange,
  onStateChange,
  onSettingsUpdated,
  onOpenOnboarding,
  onAddDevice
}) => {
  const { say } = useToast();
  const [feedbackOpen, setFeedbackOpen] = useState(false);
  const s = state.settings;

  const patch: PatchFn = async (partial, message = '設定を保存しました') => {
    try {
      const next = await window.linkflow.updateSettings(partial);
      onSettingsUpdated(next);
      if (message) say(message);
    } catch (err) {
      say(err instanceof Error ? err.message : '設定の保存に失敗しました', 'err');
    }
  };

  // Store 版では β版の項目（操作）を開かせない（古い状態が残っていても端末へ戻す）
  const current: SettingsKey = isSettingsKeyAvailable(section, FEATURES) ? section : 'devices';
  const keys = getSettingsKeys(FEATURES);
  const props = { state, patch };

  const values: Record<SettingsKey, string> = {
    devices: `${state.devices.length} 台`,
    transfer: '',
    notify: onOff(s.notificationMirrorEnabled),
    quick: onOff(s.edgeDropEnabled),
    control: 'β',
    app: ''
  };

  const select = (key: SettingsKey) => {
    setFeedbackOpen(false);
    onSectionChange(key);
  };

  return (
    <div className="settings-layout">
      <nav className="settings-nav" aria-label="設定の項目">
        {keys.map((key) => (
          <button
            key={key}
            type="button"
            className={`settings-nav-btn${current === key ? ' active' : ''}`}
            aria-current={current === key ? 'page' : undefined}
            onClick={() => select(key)}
          >
            <Icon name={SETTINGS_ICONS[key]} size={20} strokeWidth={1.9} />
            <span className="settings-nav-label">{SETTINGS_TITLES[key]}</span>
            {values[key] && <span className="settings-nav-value">{values[key]}</span>}
          </button>
        ))}
      </nav>

      <div className="settings-main">
        {current === 'devices' && (
          <DevicesSection state={state} patch={patch} onStateChange={onStateChange} onAddDevice={onAddDevice} />
        )}

        {current === 'transfer' && (
          <div className="stack" style={{ gap: 16 }}>
            <h2 className="settings-h2">{SETTINGS_TITLES.transfer}</h2>
            <Group title="保存先">
              <FolderDetail {...props} />
            </Group>
            <Group title="従量回線のとき">
              <MeteredDetail {...props} />
            </Group>
            {FEATURES.betaFeatures && (
              <Group title="APK の自動インストール（β版）">
                <ApkDetail {...props} />
              </Group>
            )}
            <Group title="スマホへ送る">
              <SendToPhoneDetail {...props} />
            </Group>
          </div>
        )}

        {current === 'notify' && (
          <div className="stack" style={{ gap: 16 }}>
            <h2 className="settings-h2">{SETTINGS_TITLES.notify}</h2>
            <ClipDetail {...props} />
          </div>
        )}

        {current === 'quick' && (
          <div className="stack" style={{ gap: 16 }}>
            <h2 className="settings-h2">{SETTINGS_TITLES.quick}</h2>
            <EdgeDetail {...props} />
          </div>
        )}

        {current === 'control' && FEATURES.betaFeatures && (
          <div className="stack" style={{ gap: 16 }}>
            <h2 className="settings-h2">{SETTINGS_TITLES.control}</h2>
            <Group title="シームレスカーソル（β版）">
              <CursorDetail {...props} />
            </Group>
            <Group title="画面ミラー（scrcpy・β版）">
              <MirrorDetail {...props} />
            </Group>
            <Group title="ワイヤレス ADB（β版）">
              <AdbDetail {...props} />
            </Group>
            <Group title="リモート電源操作">
              <PowerDetail {...props} />
            </Group>
          </div>
        )}

        {current === 'app' && !feedbackOpen && (
          <div className="stack" style={{ gap: 16 }}>
            <h2 className="settings-h2">{SETTINGS_TITLES.app}</h2>
            <Group title="クイック送信ホットキー">
              <KeyDetail {...props} />
            </Group>
            <Group title="Windows 起動時に開始">
              <StartDetail {...props} />
            </Group>
            {!FEATURES.betaFeatures && (
              <Group title="リモート電源操作">
                <PowerDetail {...props} />
              </Group>
            )}
            <Group title="ヘルプ">
              <SetCard>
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
                  onClick={() => setFeedbackOpen(true)}
                />
              </SetCard>
            </Group>
          </div>
        )}

        {current === 'app' && feedbackOpen && (
          <div className="stack-14">
            <div className="sub-head">
              <button
                type="button"
                className="icon-btn bordered"
                aria-label="アプリの設定へ戻る"
                title="戻る"
                onClick={() => setFeedbackOpen(false)}
              >
                <Icon name="back" />
              </button>
              <h2 className="settings-h2">ご意見を送る</h2>
            </div>
            <FeedbackDetail />
          </div>
        )}
      </div>
    </div>
  );
};
