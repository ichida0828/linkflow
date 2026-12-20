import React, { useCallback, useEffect, useState } from 'react';
import type { LinkFlowStateSnapshot } from '../electron/types';
import { AdbStatusChip } from './AdbStatusChip';
import { ClipboardNotifyPanel } from './ClipboardNotifyPanel';
import { ConnectionChip } from './ConnectionChip';
import { FEATURES } from './edition';
import { getNavItems, type PageKey } from './navigation';
import { Onboarding } from './Onboarding';
import { PhoneMirrorPanel } from './PhoneMirrorPanel';
import { PhotoTray } from './PhotoTray';
import { SettingsPanel, SETTINGS_TITLES, type SettingsKey } from './SettingsPanel';
import { TransferPanel } from './TransferPanel';
import { Icon } from './ui/Icon';
import { ToastProvider, useToast } from './ui/Toast';

const NAV_ITEMS = getNavItems(FEATURES);

const PAGE_TITLES: Record<PageKey, string> = {
  transfer: '送信',
  photos: '写真',
  clipboard: 'クリップボードと通知',
  phone: 'スマホ操作',
  settings: '設定'
};

const AppShell: React.FC = () => {
  const { say } = useToast();
  const [state, setState] = useState<LinkFlowStateSnapshot | null>(null);
  const [page, setPage] = useState<PageKey>('transfer');
  const [settingsSub, setSettingsSub] = useState<SettingsKey | null>(null);
  const [knocking, setKnocking] = useState(false);
  const [adbRefreshing, setAdbRefreshing] = useState(false);
  const [openPopover, setOpenPopover] = useState<'none' | 'conn' | 'adb'>('none');
  const [photoReloadTick, setPhotoReloadTick] = useState(0);
  const [onboardingOpen, setOnboardingOpen] = useState(false);

  useEffect(() => {
    let mounted = true;
    void window.linkflow.getState().then((initial) => {
      if (!mounted) return;
      setState(initial);
      if (!initial.settings.onboardingShown) {
        if (initial.pairedDevice) {
          // 既存の利用者（ペアリング済み）にはガイドを出さず、表示済みにだけする
          void window.linkflow.updateSettings({ onboardingShown: true });
        } else {
          // 未ペアリングならガイドを先に見せる（ペアリング画面への移動は閉じた後）
          setOnboardingOpen(true);
        }
      } else if (!initial.pairedDevice) {
        // 未ペアリングなら最初にペアリング画面を開く
        setPage('settings');
        setSettingsSub('pair');
      }
    });
    const unsubscribe = window.linkflow.onStateUpdated((snapshot) => {
      setState(snapshot);
    });
    return () => {
      mounted = false;
      unsubscribe();
    };
  }, []);

  const closeOnboarding = (toPairing: boolean) => {
    setOnboardingOpen(false);
    void window.linkflow
      .updateSettings({ onboardingShown: true })
      .then((next) => setState((prev) => (prev ? { ...prev, settings: next } : prev)))
      .catch(() => undefined);
    if (toPairing) {
      setOpenPopover('none');
      setPage('settings');
      setSettingsSub('pair');
    }
  };

  const goPage = (next: PageKey) => {
    setPage(next);
    setSettingsSub(null);
    setOpenPopover('none');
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

  const title = page === 'settings' && settingsSub ? SETTINGS_TITLES[settingsSub] : PAGE_TITLES[page];
  const inSub = page === 'settings' && settingsSub !== null;
  const privacy = state.settings.privacyMode;
  const notifCount = state.notifications.length;

  return (
    <div className="app-shell">
      <nav className="nav" aria-label="画面の切り替え">
        {NAV_ITEMS.map((item) => {
          const active = page === item.key;
          const badge = item.key === 'clipboard' && notifCount > 0 && !active;
          return (
            <button
              key={item.key}
              type="button"
              className={`nav-btn${active ? ' active' : ''}`}
              aria-label={item.label}
              title={item.label}
              aria-current={active ? 'page' : undefined}
              onClick={() => goPage(item.key)}
            >
              <Icon name={item.icon} size={22} strokeWidth={1.9} />
              {badge && <span className="nav-badge">{notifCount > 99 ? '99+' : notifCount}</span>}
            </button>
          );
        })}
        <div className="nav-spacer" />
        <button
          type="button"
          className={`nav-btn${page === 'settings' ? ' active' : ''}`}
          aria-label="設定"
          title="設定"
          aria-current={page === 'settings' ? 'page' : undefined}
          onClick={() => goPage('settings')}
        >
          <Icon name="gear" size={22} strokeWidth={1.9} />
        </button>
      </nav>

      <main className="main-col">
        <header className="page-head">
          {inSub && (
            <button
              type="button"
              className="icon-btn"
              aria-label="設定の一覧へ戻る"
              onClick={() => setSettingsSub(null)}
            >
              <Icon name="back" />
            </button>
          )}
          <h1 className="page-title">{title}</h1>
          {page === 'photos' && (
            <button
              type="button"
              className="icon-btn"
              aria-label="写真を再読み込み"
              title="再読み込み"
              onClick={() => setPhotoReloadTick((n) => n + 1)}
            >
              <Icon name="reload" />
            </button>
          )}
          {page === 'clipboard' && (
            <button
              type="button"
              className={`pill-btn${privacy ? ' on' : ''}`}
              aria-pressed={privacy}
              title="通知の本文と認証コードを隠します"
              onClick={() => void handleTogglePrivacy()}
            >
              <Icon name="privacy" size={16} />
              プライバシーモード
            </button>
          )}
          {FEATURES.betaFeatures && (
            <AdbStatusChip
              status={state.scrcpyStatus}
              open={openPopover === 'adb'}
              refreshing={adbRefreshing}
              onToggle={toggleAdb}
              onRefresh={() => void handleRefreshAdb()}
              onOpenAdbSettings={() => {
                setOpenPopover('none');
                setPage('settings');
                setSettingsSub('adb');
              }}
            />
          )}
          <ConnectionChip
            state={state}
            open={openPopover === 'conn'}
            knocking={knocking}
            onToggle={toggleConn}
            onReconnect={() => void handleReconnect()}
            onSelectDevice={(deviceId) => void handleSelectDevice(deviceId)}
            onOpenConnSettings={() => {
              setOpenPopover('none');
              setPage('settings');
              setSettingsSub('conn');
            }}
          />
        </header>

        <div className="page-body">
          {page === 'transfer' && <TransferPanel state={state} />}
          {page === 'photos' && <PhotoTray state={state} reloadSignal={photoReloadTick} />}
          {page === 'clipboard' && <ClipboardNotifyPanel state={state} />}
          {FEATURES.phoneControlTab && page === 'phone' && <PhoneMirrorPanel state={state} />}
          {page === 'settings' && (
            <SettingsPanel
              state={state}
              sub={settingsSub}
              onSubChange={setSettingsSub}
              onStateChange={(next) => setState(next)}
              onSettingsUpdated={(next) => setState((prev) => (prev ? { ...prev, settings: next } : prev))}
              onOpenOnboarding={() => setOnboardingOpen(true)}
            />
          )}
        </div>
      </main>
      {onboardingOpen && (
        <Onboarding
          paired={state.pairedDevice !== null && state.pairedDevice !== undefined}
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
