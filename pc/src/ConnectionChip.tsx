import React, { useEffect } from 'react';
import type { RelayConnectionState } from '../electron/relayTunnel';
import type { LinkFlowStateSnapshot } from '../electron/types';
import { BatteryIcon } from './ui/Icon';
import { describeRoute } from './ui/format';

function describeRelayStatus(relayState: RelayConnectionState, relayError: string | null): string | null {
  switch (relayState) {
    case 'connecting':
      return '中継サーバーへ接続中...';
    case 'waiting_peer':
      return 'スマートフォンの参加を待機中';
    case 'connected':
      return 'クラウド中継で接続中';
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
  onOpenConnSettings: () => void;
}

/** ヘッダー右端の接続チップと、クリックで開く詳細ポップオーバー */
export const ConnectionChip: React.FC<ConnectionChipProps> = ({
  state,
  open,
  knocking,
  onToggle,
  onReconnect,
  onOpenConnSettings
}) => {
  const connected = state.connection.wsConnected || state.connection.androidReachable;
  const route = describeRoute(connected, state.connection.transport);
  const metered = state.connection.isMetered;
  const battery = connected ? state.deviceStatus : null;
  const lowBattery = !!battery && battery.batteryLevel <= 20 && !battery.isCharging;
  const targetName = state.pairedDevice?.deviceName ?? '未ペアリング';
  const rawHost = connected ? state.connection.activeHost : null;
  const hostLabel = rawHost === '__relay__' ? 'クラウド中継' : rawHost;
  const relayDetail = describeRelayStatus(state.connection.relayState, state.connection.relayError);

  useEffect(() => {
    if (!open) return;
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onToggle();
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [open, onToggle]);

  return (
    <>
      <button
        type="button"
        className="chip"
        onClick={onToggle}
        aria-expanded={open}
        aria-label={`接続状態: ${route.short}。クリックで詳細`}
      >
        <span
          className="chip-dot"
          style={{ background: route.color, boxShadow: `0 0 0 4px ${route.soft}` }}
        />
        <span>{route.short}</span>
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
                style={{ background: route.color, boxShadow: `0 0 0 5px ${route.soft}` }}
              />
              <span style={{ fontWeight: 700, fontSize: 16 }}>
                {connected ? `${route.short} で接続中` : '未接続（再接続を待っています）'}
              </span>
            </div>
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
                接続の設定
              </button>
            </div>
          </div>
        </>
      )}
    </>
  );
};
