import React, { useCallback, useEffect, useRef, useState } from 'react';
import type { LinkFlowStateSnapshot } from '../electron/types';
import { AdbStatusChip } from './AdbStatusChip';
import { ConnectionChip } from './ConnectionChip';
import { FEATURES } from './edition';
import {
  getNavItems,
  isPageLockedWhenUnpaired,
  navLabel,
  PAGE_TITLES,
  type PageKey,
  type SettingsKey
} from './navigation';
import { Onboarding } from './Onboarding';
import { PhoneMirrorPanel } from './PhoneMirrorPanel';
import { ReceivePanel } from './ReceivePanel';
import { SettingsPanel } from './SettingsPanel';
import { TransferPanel } from './TransferPanel';
import { Icon } from './ui/Icon';
import { ToastProvider, useToast } from './ui/Toast';

const NAV_ITEMS = getNavItems(FEATURES);

const AppShell: React.FC = () => {
  const { say } = useToast();
  const [state, setState] = useState<LinkFlowStateSnapshot | null>(null);
  const [page, setPage] = useState<PageKey>('send');
  const [settingsKey, setSettingsKey] = useState<SettingsKey>('devices');
  /** 端末を追加するために「送る」ページへ QR を出している */
  const [addingDevice, setAddingDevice] = useState(false);
  const [knocking, setKnocking] = useState(false);
  const [adbRefreshing, setAdbRefreshing] = useState(false);
  const [openPopover, setOpenPopover] = useState<'none' | 'conn' | 'adb'>('none');
  const [onboardingOpen, setOnboardingOpen] = useState(false);
  const deviceCountRef = useRef<number | null>(null);

  useEffect(() => {
    let mounted = true;
    void window.linkflow.getState().then((initial) => {
      if (!mounted) return;
      setState(initial);
    });
    const unsubscribe = window.linkflow.onStateUpdated((snapshot) => {
      setState(snapshot);
    });
    return () => {
      mounted = false;
      unsubscribe();
    };
  }, []);

  // 端末が増えたら（ペアリングできたら）QR の画面を閉じる
  const deviceCount = state?.devices.length ?? null;
  useEffect(() => {
    const prev = deviceCountRef.current;
    deviceCountRef.current = deviceCount;
    if (prev !== null && deviceCount !== null && deviceCount > prev) {
      setAddingDevice(false);
    }
  }, [deviceCount]);

  const goPage = (next: PageKey) => {
    setPage(next);
    setOpenPopover('none');
    if (next !== 'send') setAddingDevice(false);
  };

  const goSettings = (key: SettingsKey) => {
    setPage('settings');
    setSettingsKey(key);
    setAddingDevice(false);
    setOpenPopover('none');
  };

  const closeOnboarding = (toPairing: boolean) => {
    setOnboardingOpen(false);
    void window.linkflow
      .updateSettings({ onboardingShown: true })
      .then((next) => setState((prev) => (prev ? { ...prev, settings: next } : prev)))
      .catch(() => undefined);
    if (toPairing) {
      setOpenPopover('none');
      setPage('send');
      setAddingDevice(true);
    }
  };

  const toggleConn = useCallback(() => {
    setOpenPopover((v) => (v === 'conn' ? 'none' : 'conn'));
  }, []);

  const toggleAdb = useCallback(() => {
    setOpenPopover((v) => (v === 'adb' ? 'none' : 'adb'));
  }, []);

  const handleReconnect = async () => {
    setKnocking(true);
    try {
      await window.linkflow.triggerKnock();
      say('スマホに再接続を呼びかけました', 'info');
    } catch (e) {
      say(e instanceof Error ? e.message : '再接続に失敗しました', 'err');
    } finally {
      setKnocking(false);
      setOpenPopover('none');
    }
  };

  const handleSelectDevice = async (deviceId: string) => {
    try {
      const next = await window.linkflow.selectDevice(deviceId);
      setState(next);
      const name = next.devices.find((d) => d.deviceId === next.activeDeviceId)?.deviceName;
      say(name ? `操作の対象を ${name} に切り替えました` : '操作の対象を切り替えました');
    } catch (e) {
      say(e instanceof Error ? e.message : '端末の切り替えに失敗しました', 'err');
    }
  };

  const handleRefreshAdb = async () => {
    setAdbRefreshing(true);
    try {
      const next = await window.linkflow.getScrcpyStatus();
      setState((prev) => (prev ? { ...prev, scrcpyStatus: next } : prev));
      say('ADB の接続状態を確認しました');
    } catch (e) {
      say(e instanceof Error ? e.message : 'ADB 状態の確認に失敗しました', 'err');
    } finally {
      setAdbRefreshing(false);
    }
  };

  const handleTogglePrivacy = async () => {
    try {
      const next = await window.linkflow.togglePrivacyMode();
      setState((prev) => (prev ? { ...prev, settings: next } : prev));
      say(next.privacyMode ? 'プライバシーモードを有効にしました' : 'プライバシーモードを解除しました');
    } catch (e) {
      say(e instanceof Error ? e.message : 'プライバシーモードの切り替えに失敗しました', 'err');
    }
  };

  if (!state) {
    return <div className="boot">LinkFlow を起動しています...</div>;
  }

  const paired = state.pairedDevice !== null && state.pairedDevice !== undefined;
  // 未ペアリングのときは「受け取る」「操作する」へ入れない（古い状態が残っていても「送る」へ戻す）
  const current: PageKey =
    !paired && isPageLockedWhenUnpaired(page) ? 'send' : !FEATURES.phoneControlTab && page === 'control' ? 'send' : page;
  const notifCount = state.notifications.length;

  return (
    <div className="app-shell">
      <nav className="nav" aria-label="画面の切り替え">
        {NAV_ITEMS.map((item) => {
          const active = current === item.key;
          const locked = !paired && isPageLockedWhenUnpaired(item.key);
          const label = navLabel(item, { paired, badge: notifCount });
          const badge = item.key === 'receive' && notifCount > 0 && !locked;
          return (
            <button
              key={item.key}
              type="button"
              className={`nav-btn${active ? ' active' : ''}`}
              aria-label={label}
              title={label}
              aria-current={active ? 'page' : undefined}
              disabled={locked}
              onClick={() => goPage(item.key)}
            >
              <Icon name={item.icon} size={26} strokeWidth={2} />
              {badge && (
                <span className="nav-badge" aria-hidden="true">
                  {notifCount > 99 ? '99+' : notifCount}
                </span>
              )}
            </button>
          );
        })}
        <div className="nav-spacer" />
        <button
          type="button"
          className={`nav-btn${current === 'settings' ? ' active' : ''}`}
          aria-label={PAGE_TITLES.settings}
          title={PAGE_TITLES.settings}
          aria-current={current === 'settings' ? 'page' : undefined}
          onClick={() => goPage('settings')}
        >
          <Icon name="gear" size={26} strokeWidth={2} />
        </button>
      </nav>

      <main className="main-col">
        <header className="page-head">
          <h1 className="page-title">{PAGE_TITLES[current]}</h1>
          <div className="page-head-chips">
            {FEATURES.betaFeatures && paired && (
              <AdbStatusChip
                status={state.scrcpyStatus}
                open={openPopover === 'adb'}
                refreshing={adbRefreshing}
                onToggle={toggleAdb}
                onRefresh={() => void handleRefreshAdb()}
                onOpenAdbSettings={() => goSettings('control')}
              />
            )}
            <ConnectionChip
              state={state}
              open={openPopover === 'conn'}
              knocking={knocking}
              onToggle={toggleConn}
              onReconnect={() => void handleReconnect()}
              onSelectDevice={(deviceId) => void handleSelectDevice(deviceId)}
              onOpenConnSettings={() => goSettings('devices')}
            />
          </div>
        </header>

        <div className="page-body">
          {current === 'send' && (
            <TransferPanel
              state={state}
              addingDevice={addingDevice}
              onStateChange={setState}
              onCancelAdding={() => setAddingDevice(false)}
            />
          )}
          {current === 'receive' && (
            <ReceivePanel state={state} onTogglePrivacy={() => void handleTogglePrivacy()} />
          )}
          {FEATURES.phoneControlTab && current === 'control' && <PhoneMirrorPanel state={state} />}
          {current === 'settings' && (
            <SettingsPanel
              state={state}
              section={settingsKey}
              onSectionChange={setSettingsKey}
              onStateChange={(next) => setState(next)}
              onSettingsUpdated={(next) => setState((prev) => (prev ? { ...prev, settings: next } : prev))}
              onOpenOnboarding={() => setOnboardingOpen(true)}
              onAddDevice={() => {
                setPage('send');
                setAddingDevice(true);
              }}
            />
          )}
        </div>
      </main>
      {onboardingOpen && (
        <Onboarding
          paired={paired}
          onClose={() => closeOnboarding(false)}
          onOpenPairing={() => closeOnboarding(true)}
        />
      )}
    </div>
  );
};

export const App: React.FC = () => (
  <ToastProvider>
    <AppShell />
  </ToastProvider>
);
