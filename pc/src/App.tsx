import React, { useEffect, useState } from 'react';
import type { TransportType } from '../electron/protocol';
import type { LinkFlowStateSnapshot } from '../electron/types';
import { ClipboardNotifyPanel } from './ClipboardNotifyPanel';
import { PairingPanel } from './PairingPanel';
import { PhoneMirrorPanel } from './PhoneMirrorPanel';
import { PhotoTray } from './PhotoTray';
import { SettingsPanel } from './SettingsPanel';
import { TransferPanel } from './TransferPanel';

type TabKey = 'transfer' | 'clipboard' | 'phone-mirror' | 'photos' | 'pairing' | 'settings';

function formatTransport(t: TransportType | null): string {
  switch (t) {
    case 'lan':
      return '同一 Wi-Fi (LAN)';
    case 'tethering':
      return 'テザリング直結';
    case 'tailscale':
      return 'Tailscale';
    default:
      return '未接続';
  }
}

export const App: React.FC = () => {
  const [state, setState] = useState<LinkFlowStateSnapshot | null>(null);
  const [activeTab, setActiveTab] = useState<TabKey>('transfer');
  const [knocking, setKnocking] = useState(false);

  useEffect(() => {
    let mounted = true;
    void window.linkflow.getState().then((initial) => {
      if (!mounted) return;
      setState(initial);
      if (!initial.pairedDevice) {
        setActiveTab('pairing');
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

  const handleReconnect = async () => {
    setKnocking(true);
    try {
      await window.linkflow.triggerKnock();
    } finally {
      setKnocking(false);
    }
  };

  if (!state) {
    return (
      <div className="app-shell" style={{ justifyContent: 'center', alignItems: 'center' }}>
        <div className="muted">LinkFlow を起動しています...</div>
      </div>
    );
  }

  const isConnected = state.connection.wsConnected || state.connection.androidReachable;

  return (
    <div className="app-shell">
      <header className="app-header">
        <div className="brand">
          <div className="brand-badge">LF</div>
          <div>
            <div className="brand-title">LinkFlow</div>
            <div className="brand-sub">
              {state.pcName}
              {state.pairedDevice ? ` ⇄ ${state.pairedDevice.deviceName}` : '（未ペアリング）'}
            </div>
          </div>
        </div>

        <div className="status-bar">
          <span className="pill">
            <span className={`pill-dot ${isConnected ? 'ok' : 'err'}`} />
            {isConnected ? formatTransport(state.connection.transport) : '未接続'}
          </span>

          {state.connection.isMetered && (
            <span className="pill" style={{ borderColor: 'var(--warn)', color: '#fcd34d' }}>
              <span className="pill-dot warn" />
              5G / 従量回線
            </span>
          )}

          {state.deviceStatus && (
            <span
              className="pill"
              style={
                state.deviceStatus.batteryLevel <= 20 && !state.deviceStatus.isCharging
                  ? { borderColor: 'var(--err)', color: '#fca5a5' }
                  : undefined
              }
            >
              <span
                className={`pill-dot ${
                  state.deviceStatus.batteryLevel <= 20 && !state.deviceStatus.isCharging ? 'err' : 'ok'
                }`}
              />
              電池 {state.deviceStatus.batteryLevel}%
              {state.deviceStatus.isCharging ? '（充電中）' : ''}
            </span>
          )}

          {state.settings.privacyMode && (
            <span className="pill" style={{ borderColor: 'var(--warn)', color: '#fcd34d' }}>
              <span className="pill-dot warn" />
              プライバシーモード
            </span>
          )}

          {state.pairedDevice && (
            <button
              className="btn"
              onClick={() => void handleReconnect()}
              disabled={knocking}
            >
              {knocking ? '探索中...' : '再接続'}
            </button>
          )}
        </div>
      </header>

      <nav className="nav-tabs">
        <button
          className={`tab-btn ${activeTab === 'transfer' ? 'active' : ''}`}
          onClick={() => setActiveTab('transfer')}
        >
          送信・履歴
        </button>
        <button
          className={`tab-btn ${activeTab === 'clipboard' ? 'active' : ''}`}
          onClick={() => setActiveTab('clipboard')}
        >
          クリップボード・通知
          {state.notifications.length > 0 ? ` (${state.notifications.length})` : ''}
        </button>
        <button
          className={`tab-btn ${activeTab === 'phone-mirror' ? 'active' : ''}`}
          onClick={() => setActiveTab('phone-mirror')}
        >
          スマホ操作
        </button>
        <button
          className={`tab-btn ${activeTab === 'photos' ? 'active' : ''}`}
          onClick={() => setActiveTab('photos')}
        >
          写真トレイ
        </button>
        <button
          className={`tab-btn ${activeTab === 'pairing' ? 'active' : ''}`}
          onClick={() => setActiveTab('pairing')}
        >
          ペアリング
        </button>
        <button
          className={`tab-btn ${activeTab === 'settings' ? 'active' : ''}`}
          onClick={() => setActiveTab('settings')}
        >
          設定
        </button>
      </nav>

      <main className="main-content">
        {activeTab === 'transfer' && <TransferPanel state={state} />}
        {activeTab === 'clipboard' && <ClipboardNotifyPanel state={state} />}
        {activeTab === 'phone-mirror' && <PhoneMirrorPanel state={state} />}
        {activeTab === 'photos' && <PhotoTray state={state} />}
        {activeTab === 'pairing' && (
          <PairingPanel state={state} onStateChange={(next) => setState(next)} />
        )}
        {activeTab === 'settings' && (
          <SettingsPanel
            settings={state.settings}
            seamlessCursor={state.seamlessCursor}
            onUpdated={(next) => setState((prev) => (prev ? { ...prev, settings: next } : prev))}
          />
        )}
      </main>
    </div>
  );
};
