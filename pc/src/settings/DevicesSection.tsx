import React, { useState } from 'react';
import type { PairedDeviceRuntimeSummary, LinkFlowStateSnapshot } from '../../electron/types';
import { describeRelayStatus } from '../ConnectionChip';
import { EDITION } from '../edition';
import { BatteryIcon, Icon, type IconName } from '../ui/Icon';
import { ConfirmDialog } from '../ui/ConfirmDialog';
import { describeConnection, formatClock } from '../ui/format';
import { Switch } from '../ui/parts';
import { useToast } from '../ui/Toast';
import { DiagnosticsView, RelayUrlItem, type PatchFn } from './SettingsDetails';
import { SetCard } from './SettingsParts';

interface DevicesSectionProps {
  state: LinkFlowStateSnapshot;
  patch: PatchFn;
  onStateChange: (snapshot: LinkFlowStateSnapshot) => void;
  onAddDevice: () => void;
}

/** 経路ごとの小さなアイコン（点と同じ色で出す） */
const ROUTE_ICONS: Record<string, IconName> = {
  lan: 'wifi',
  tethering: 'phone',
  p2p: 'link',
  relay: 'cloud'
};

/** 設定 > 端末。端末の一覧・追加・外出先・診断・詳しい情報 */
export const DevicesSection: React.FC<DevicesSectionProps> = ({ state, patch, onStateChange, onAddDevice }) => {
  const { say } = useToast();
  const [unpairTarget, setUnpairTarget] = useState<{ deviceId: string; deviceName: string } | null>(null);
  const [diagOpen, setDiagOpen] = useState(false);
  const [detailsOpen, setDetailsOpen] = useState(false);
  const [togglingFind, setTogglingFind] = useState(false);
  const settings = state.settings;
  const devices = state.devices;
  const atLimit = devices.length >= state.maxPairedDevices;
  const store = EDITION === 'store';

  const handleToggleFind = async () => {
    setTogglingFind(true);
    try {
      const active = await window.linkflow.toggleFindPhone();
      say(active ? 'スマホを鳴らしています' : 'スマホの鳴動を止めました');
    } catch (e) {
      say(e instanceof Error ? e.message : 'スマホの鳴動操作に失敗しました', 'err');
    } finally {
      setTogglingFind(false);
    }
  };

  const handleSelect = async (device: PairedDeviceRuntimeSummary) => {
    try {
      onStateChange(await window.linkflow.selectDevice(device.deviceId));
      say(`操作の対象を ${device.deviceName} に切り替えました`);
    } catch (e) {
      say(e instanceof Error ? e.message : '端末の切り替えに失敗しました', 'err');
    }
  };

  const handleUnpair = async () => {
    if (!unpairTarget) return;
    const { deviceId, deviceName } = unpairTarget;
    setUnpairTarget(null);
    try {
      onStateChange(await window.linkflow.unpairDevice(deviceId));
      say(`${deviceName} のペアリングを解除しました`);
    } catch (e) {
      say(e instanceof Error ? e.message : 'ペアリングの解除に失敗しました', 'err');
    }
  };

  if (diagOpen) {
    return (
      <div className="stack-14">
        <div className="sub-head">
          <button
            type="button"
            className="icon-btn bordered"
            aria-label="端末の設定へ戻る"
            title="戻る"
            onClick={() => setDiagOpen(false)}
          >
            <Icon name="back" />
          </button>
          <h2 className="settings-h2">診断</h2>
        </div>
        <DiagnosticsView />
      </div>
    );
  }

  const paired = state.pairedDevice;
  const route = describeConnection(state.connection);
  const connected = state.connection.wsConnected;
  const rawHost = connected ? state.connection.activeHost : null;
  const p2pActive = connected && state.connection.transport === 'p2p';
  const hostLabel = rawHost === '__relay__' ? (p2pActive ? 'P2P' : 'クラウド中継') : rawHost;
  const battery = connected ? state.deviceStatus : null;
  const activeDevice = devices.find((d) => d.isActive);
  const relayDetail = describeRelayStatus(state.connection.relayState, state.connection.relayError, p2pActive);

  return (
    <div className="stack" style={{ gap: 16 }}>
      <h2 className="settings-h2">端末</h2>

      {devices.length === 0 ? (
        <div className="list">
          <div className="list-empty">まだペアリングした端末はありません。</div>
        </div>
      ) : (
        <div className="list">
          {devices.map((device) => {
            const r = describeConnection(device);
            const isConnected = device.wsConnected;
            const battery = isConnected ? device.deviceStatus : null;
            return (
              <div key={device.deviceId} className="device-row">
                <span className="device-dot" style={{ background: isConnected ? r.color : 'var(--r-none)' }} />
                <span className={`device-name ellipsis${device.isActive || isConnected ? '' : ' off'}`}>
                  {device.deviceName}
                </span>
                {isConnected && (
                  <span
                    className="device-route"
                    role="img"
                    aria-label={r.path}
                    title={r.path}
                    style={{ color: r.color }}
                  >
                    <Icon name={ROUTE_ICONS[r.key] ?? 'wifi'} size={19} />
                  </span>
                )}
                {battery && (
                  <span className="device-batt" title="電池の残り">
                    <BatteryIcon />
                    {battery.batteryLevel}%
                  </span>
                )}
                {device.isActive ? (
                  <button
                    type="button"
                    className={`btn${state.findPhoneActive ? ' danger' : ''}`}
                    aria-label={
                      state.findPhoneActive ? `${device.deviceName}の鳴動を止める` : `${device.deviceName}を鳴らして探す`
                    }
                    title={state.findPhoneActive ? '鳴動を止める' : `${device.deviceName}を鳴らして探す`}
                    disabled={!isConnected || togglingFind}
                    onClick={() => void handleToggleFind()}
                  >
                    <Icon name="bell" size={17} />
                    {state.findPhoneActive ? '鳴動を止める' : '鳴らして探す'}
                  </button>
                ) : (
                  <button
                    type="button"
                    className="icon-btn bordered"
                    aria-label={`${device.deviceName}に切り替える`}
                    title={`${device.deviceName}に切り替える`}
                    onClick={() => void handleSelect(device)}
                  >
                    <Icon name="swap" size={18} />
                  </button>
                )}
                <button
                  type="button"
                  className="icon-btn bordered danger-ink"
                  aria-label={`${device.deviceName}のペアリングを解除`}
                  title={`${device.deviceName}のペアリングを解除`}
                  onClick={() => setUnpairTarget({ deviceId: device.deviceId, deviceName: device.deviceName })}
                >
                  <Icon name="trash" size={18} />
                </button>
              </div>
            );
          })}
        </div>
      )}

      <button
        type="button"
        className="btn soft add-device"
        disabled={atLimit}
        title={atLimit ? `最大 ${state.maxPairedDevices} 台まで登録済みです` : undefined}
        onClick={onAddDevice}
      >
        <Icon name="plus" size={18} />
        端末を追加
      </button>
      {atLimit && (
        <div className="muted text-13">最大 {state.maxPairedDevices} 台まで登録済みです（いま {devices.length} 台）。</div>
      )}

      <SetCard>
        <div className="set-item">
          <div className="set-item-head">
            <span className="set-lead">
              <Icon name="cloud" size={20} />
            </span>
            <div className="set-item-text">
              <div className="set-item-label">外出先</div>
              {store && (
                <div className="set-item-desc">スマホの LinkFlow で定期購入か無料コードが要ります</div>
              )}
            </div>
            <Switch
              checked={settings.relayEnabled}
              onChange={(v) => void patch({ relayEnabled: v })}
              label="外出先でもつなぐ"
            />
          </div>
        </div>
        <div className="set-item">
          <div className="set-item-head">
            <span className="set-lead">
              <Icon name="pulse" size={20} />
            </span>
            <div className="set-item-text">
              <div className="set-item-label">診断</div>
            </div>
            <button
              type="button"
              className="icon-btn ghost"
              aria-label="つながらない理由を調べる"
              title="つながらない理由を調べる"
              onClick={() => setDiagOpen(true)}
            >
              <Icon name="chevron" size={18} />
            </button>
          </div>
        </div>
      </SetCard>

      <button
        type="button"
        className="fold-btn"
        aria-expanded={detailsOpen}
        onClick={() => setDetailsOpen((v) => !v)}
      >
        <Icon name="chevron" size={16} />
        詳しい情報
      </button>
      {detailsOpen && (
        <div className="stack-14">
          <div className="card">
            <div className="kv">
              <span>接続先</span>
              <span>
                {paired ? (hostLabel ? `${paired.deviceName}（${hostLabel}）` : paired.deviceName) : '未ペアリング'}
              </span>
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
              {state.connection.isMetered && (
                <>
                  <span>回線</span>
                  <span>5G / 従量回線</span>
                </>
              )}
              {activeDevice && (
                <>
                  <span>端末 ID</span>
                  <span className="mono">{activeDevice.deviceId}</span>
                  <span>LAN</span>
                  <span className="mono">
                    {activeDevice.lastLanIp ?? '未検出'}:{activeDevice.androidPort}
                  </span>
                  <span>最後に確認</span>
                  <span>{activeDevice.lastSeenAt ? formatClock(activeDevice.lastSeenAt) : '未確認'}</span>
                </>
              )}
              {paired && (
                <>
                  <span>スマホの証明書</span>
                  <span className="mono" title={paired.androidCertFingerprint}>
                    SHA-256 {paired.androidCertFingerprint}
                  </span>
                </>
              )}
              <span>PC の名前</span>
              <span>{state.pcName}</span>
              <span>PC の証明書</span>
              <span className="mono" title={state.certFingerprint}>
                SHA-256 {state.certFingerprint}
              </span>
            </div>
          </div>
          <SetCard>
            <RelayUrlItem state={state} patch={patch} />
          </SetCard>
        </div>
      )}

      {unpairTarget && (
        <ConfirmDialog
          title={`${unpairTarget.deviceName} のペアリングを解除しますか？`}
          body="この端末とのファイル・クリップボード・通知のやり取りが止まります。もう一度つなぐには、QR コードの読み取りが必要です。"
          confirmLabel="解除する"
          onConfirm={() => void handleUnpair()}
          onCancel={() => setUnpairTarget(null)}
        />
      )}
    </div>
  );
};
