import React, { useEffect } from 'react';
import type { RelayConnectionState } from '../electron/relayTunnel';
import type { LinkFlowStateSnapshot } from '../electron/types';
import { BatteryIcon } from './ui/Icon';
import { describeConnection } from './ui/format';

export function describeRelayStatus(
  relayState: RelayConnectionState,
  relayError: string | null,
  p2pActive = false
): string | null {
  switch (relayState) {
    case 'connecting':
      return '中継サーバーへ接続中...';
    case 'waiting_peer':
      return 'スマートフォンの参加を待機中';
    case 'connected':
      return p2pActive ? 'P2P で接続中（クラウド中継は待機）' : 'クラウド中継で接続中';
    case 'error':
      return relayError ? `接続エラー: ${relayError}` : '接続エラー';
    default:
      return null;
  }
}

interface ConnectionChipProps {
  state: LinkFlowStateSnapshot;
  open: boolean;
  knocking: boolean;
  onToggle: () => void;
  onReconnect: () => void;
  /** 操作の対象（アクティブ端末）を切り替える */
  onSelectDevice?: (deviceId: string) => void;
  onOpenConnSettings: () => void;
}

/** ヘッダー右端の接続チップと、クリックで開く詳細ポップオーバー */
export const ConnectionChip: React.FC<ConnectionChipProps> = ({
  state,
  open,
  knocking,
  onToggle,
  onReconnect,
  onSelectDevice,
  onOpenConnSettings
}) => {
  const connected = state.connection.wsConnected;
  const route = describeConnection(state.connection);
  const metered = state.connection.isMetered;
  const battery = connected ? state.deviceStatus : null;
  const lowBattery = !!battery && battery.batteryLevel <= 20 && !battery.isCharging;
  const targetName = state.pairedDevice?.deviceName ?? '未ペアリング';
  // 2 台以上ペアリングしているときだけ、チップに端末名を出し、ポップオーバーで切り替えられる
  const multiDevice = state.devices.length >= 2;
  const rawHost = connected ? state.connection.activeHost : null;
  const p2pActive = connected && state.connection.transport === 'p2p';
  const hostLabel = rawHost === '__relay__' ? (p2pActive ? 'P2P' : 'クラウド中継') : rawHost;
  const relayDetail = describeRelayStatus(state.connection.relayState, state.connection.relayError, p2pActive);

  useEffect(() => {
    if (!open) return;
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onToggle();
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [open, onToggle]);

  const paired = !!state.pairedDevice;
  const chipLabel = !paired
    ? '未ペアリング'
    : [targetName, route.short, battery ? `電池 ${battery.batteryLevel}%` : null].filter(Boolean).join('・');

  return (
    <>
      <button
        type="button"
        className="chip"
        onClick={onToggle}
        aria-expanded={open}
        aria-haspopup="dialog"
        aria-label={`${chipLabel}（押すと接続の詳細）`}
        title={chipLabel}
      >
        <span className="chip-dot" style={{ background: paired ? route.color : 'var(--r-none)' }} />
        {paired ? (
          <>
            <span className="chip-name">{targetName}</span>
            <span className={connected ? undefined : 'chip-off'}>{route.short}</span>
          </>
        ) : (
          <span>未ペアリング</span>
        )}
        {metered && <span className="pill warn xs">従量</span>}
        {battery && (
          <>
            <span className="chip-sep" />
            <span className={`chip-batt${lowBattery ? ' low' : ''}`}>
              <BatteryIcon />
              {battery.batteryLevel}%
            </span>
          </>
        )}
      </button>

      {open && (
        <>
          <button
            type="button"
            className="popover-backdrop"
            onClick={onToggle}
            aria-label="接続の詳細を閉じる"
            tabIndex={-1}
          />
          <div className="popover" role="dialog" aria-label="接続の詳細">
            <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
              <span
                className="status-dot"
                style={{ background: route.color }}
              />
              <span style={{ fontWeight: 700, fontSize: 16 }}>
                {connected
                  ? `${route.short} で接続中`
                  : route.key === 'connecting'
                    ? '接続しています…'
                    : !paired
                    ? 'スマホとまだつながっていません'
                    : '未接続（再接続を待っています）'}
              </span>
            </div>
            {multiDevice && (
              <div className="device-switch" role="radiogroup" aria-label="操作の対象にする端末">
                <div className="muted small">操作の対象（送信・写真・スマホを鳴らす）</div>
                {state.devices.map((device) => {
                  const deviceRoute = describeConnection(device);
                  return (
                    <button
                      key={device.deviceId}
                      type="button"
                      role="radio"
                      aria-checked={device.isActive}
                      className={`device-switch-row${device.isActive ? ' active' : ''}`}
                      onClick={() => onSelectDevice?.(device.deviceId)}
                    >
                      <span
                        className="chip-dot"
                        style={{ background: deviceRoute.color }}
                      />
                      <span className="device-switch-name ellipsis">{device.deviceName}</span>
                      <span className="muted small">{deviceRoute.short}</span>
                      {device.deviceStatus && (
                        <span className="muted small">{device.deviceStatus.batteryLevel}%</span>
                      )}
                      {device.isActive && <span className="pill pri xs">操作中</span>}
                    </button>
                  );
                })}
              </div>
            )}
            <div className="kv">
              <span>接続先</span>
              <span>{hostLabel ? `${targetName}（${hostLabel}）` : targetName}</span>
              <span>経路</span>
              <span>{route.path}</span>
              {relayDetail && (
                <>
                  <span>中継</span>
                  <span>{relayDetail}</span>
                </>
              )}
              {battery && (
                <>
                  <span>電池</span>
                  <span>
                    {battery.batteryLevel}%（{battery.isCharging ? '充電中' : '充電していません'}）
                  </span>
                </>
              )}
              {metered && (
                <>
                  <span>回線</span>
                  <span>5G / 従量回線</span>
                </>
              )}
            </div>
            <div style={{ display: 'grid', gridTemplateColumns: 'repeat(2, minmax(0, 1fr))', gap: 8 }}>
              <button
                type="button"
                className="btn pri"
                disabled={!state.pairedDevice || knocking}
                onClick={onReconnect}
              >
                {knocking ? '探索中...' : '再接続'}
              </button>
              <button type="button" className="btn" onClick={onOpenConnSettings}>
                端末の設定
              </button>
            </div>
          </div>
        </>
      )}
    </>
  );
};
