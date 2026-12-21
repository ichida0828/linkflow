import React, { useEffect, useState } from 'react';
import type { LinkFlowStateSnapshot, PairingDisplayInfo } from '../electron/types';
import { describeConnection, formatClock } from './ui/format';
import { ConfirmDialog } from './ui/ConfirmDialog';
import { Card } from './ui/parts';
import { useToast } from './ui/Toast';

interface PairingPanelProps {
  state: LinkFlowStateSnapshot;
  onStateChange: (snapshot: LinkFlowStateSnapshot) => void;
}

/** 設定 > ペアリング の中身。未ペアリングのときは QR を自動で出す。 */
export const PairingPanel: React.FC<PairingPanelProps> = ({ state, onStateChange }) => {
  const { say } = useToast();
  const [pairing, setPairing] = useState<PairingDisplayInfo | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  /** 解除の確認を出している端末 */
  const [unpairTarget, setUnpairTarget] = useState<{ deviceId: string; deviceName: string } | null>(null);

  const handleGenerate = async () => {
    setLoading(true);
    setError(null);
    try {
      const info = await window.linkflow.generatePairing();
      setPairing(info);
    } catch (e) {
      setError(e instanceof Error ? e.message : 'ペアリング情報の生成に失敗しました');
    } finally {
      setLoading(false);
    }
  };

  // QR の期限（5 分）が切れたら、期限切れだと分かる表示に切り替える
  const [expired, setExpired] = useState(false);
  useEffect(() => {
    setExpired(false);
    if (!pairing) return;
    const remaining = pairing.expiresAt - Date.now();
    if (remaining <= 0) {
      setExpired(true);
      return;
    }
    const timer = setTimeout(() => setExpired(true), remaining);
    return () => clearTimeout(timer);
  }, [pairing]);

  useEffect(() => {
    if (!state.pairedDevice && !pairing) {
      void handleGenerate();
    }
  }, [state.pairedDevice]);

  const handleCopyUri = async () => {
    if (!pairing) return;
    try {
      await navigator.clipboard.writeText(pairing.uri);
      say('ペアリング用の URI をコピーしました');
    } catch {
      say('URI のコピーに失敗しました', 'err');
    }
  };

  const handleUnpair = async () => {
    if (!unpairTarget) return;
    const { deviceId, deviceName } = unpairTarget;
    setUnpairTarget(null);
    setError(null);
    try {
      const next = await window.linkflow.unpairDevice(deviceId);
      onStateChange(next);
      setPairing(null);
      say(`${deviceName} のペアリングを解除しました`);
    } catch (e) {
      setError(e instanceof Error ? e.message : 'ペアリングの解除に失敗しました');
    }
  };

  const handleSelect = async (deviceId: string) => {
    try {
      onStateChange(await window.linkflow.selectDevice(deviceId));
    } catch (e) {
      setError(e instanceof Error ? e.message : '端末の切り替えに失敗しました');
    }
  };

  const devices = state.devices;
  const paired = state.pairedDevice;
  const multi = devices.length >= 2;
  const atLimit = devices.length >= state.maxPairedDevices;

  return (
    <div className="stack-14">
      {devices.length > 0 ? (
        devices.map((device) => {
          const route = describeConnection(device);
          const isActivePublic = paired && paired.deviceId === device.deviceId;
          return (
            <Card key={device.deviceId}>
              <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
                <span
                  className="status-dot"
                  style={{ background: route.color, boxShadow: `0 0 0 5px ${route.soft}` }}
                />
                <span style={{ fontWeight: 700, fontSize: 16 }}>
                  {device.deviceName} とペアリング済み
                </span>
                {multi && device.isActive && <span className="pill pri xs">操作中</span>}
              </div>
              <div className="kv">
                <span>端末 ID</span>
                <span className="mono">{device.deviceId}</span>
                <span>状態</span>
                <span>{route.short}</span>
                <span>LAN</span>
                <span>
                  {device.lastLanIp ?? '未検出'}:{device.androidPort}
                </span>
                {isActivePublic && (
                  <>
                    <span>クラウド中継</span>
                    <span>
                      {state.settings.relayEnabled
                        ? state.settings.relayUrl.trim() || 'URL 未設定'
                        : '無効'}
                    </span>
                    <span>証明書</span>
                    <span className="mono" title={paired.androidCertFingerprint}>
                      SHA-256 {paired.androidCertFingerprint}
                    </span>
                  </>
                )}
              </div>
              <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
                {multi && !device.isActive && (
                  <button type="button" className="btn" onClick={() => void handleSelect(device.deviceId)}>
                    この端末を操作の対象にする
                  </button>
                )}
                <button
                  type="button"
                  className="btn danger"
                  onClick={() => setUnpairTarget({ deviceId: device.deviceId, deviceName: device.deviceName })}
                >
                  ペアリングを解除
                </button>
              </div>
            </Card>
          );
        })
      ) : (
        <Card>
          <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
            <span className="status-dot" style={{ background: 'var(--r-none)' }} />
            <span style={{ fontWeight: 700, fontSize: 16 }}>未ペアリング</span>
          </div>
          <div className="text-13 muted">
            Android 側の LinkFlow アプリで下の QR コードを読み取るか、ペアリング用の文字列（URI）を貼り付けてください。
          </div>
        </Card>
      )}

      {devices.length > 0 && (
        <Card>
          <div className="text-13 muted">
            スマホ・タブレットは最大 {state.maxPairedDevices} 台までペアリングできます（いま {devices.length} 台）。
            全部同時につながり、受信・通知・電池はすべての端末から、送信や写真などの操作は「操作中」の端末に対して行います。
          </div>
          <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
            <button
              type="button"
              className="btn"
              disabled={loading || atLimit}
              onClick={() => void handleGenerate()}
            >
              {atLimit ? `最大 ${state.maxPairedDevices} 台まで登録済み` : '別の端末を追加（QR を発行）'}
            </button>
          </div>
        </Card>
      )}

      {error && (
        <div className="banner err" role="alert">
          {error}
        </div>
      )}

      {pairing && (
        <Card>
          <div style={{ display: 'flex', gap: 18, alignItems: 'center', flexWrap: 'wrap' }}>
            <div className={expired ? 'qr-box expired' : 'qr-box'}>
              <img
                src={pairing.qrDataUrl}
                alt={expired ? '期限切れのペアリング QR コード' : 'LinkFlow ペアリング QR コード'}
              />
              {expired && (
                <div className="qr-expired-cover">
                  <span className="qr-expired-label">期限切れ</span>
                  <button
                    type="button"
                    className="btn sm pri"
                    disabled={loading}
                    onClick={() => void handleGenerate()}
                  >
                    {loading ? '生成中...' : '新しい QR を出す'}
                  </button>
                </div>
              )}
            </div>
            <div style={{ flex: 1, minWidth: 240, display: 'flex', flexDirection: 'column', gap: 8 }}>
              {expired ? (
                <>
                  <div style={{ fontWeight: 600 }}>この QR は期限が切れました</div>
                  <div className="text-13 qr-expired-note" role="status">
                    {formatClock(pairing.expiresAt)} で期限が切れたため、読み取ってもペアリングできません。「新しい QR を出す」を押してください。
                  </div>
                </>
              ) : (
                <>
                  <div style={{ fontWeight: 600 }}>スマホの LinkFlow でこの QR を読み取ってください</div>
                  <div className="text-13 muted">
                    5 分間・1 回限り有効（{formatClock(pairing.expiresAt)} まで）
                  </div>
                </>
              )}
              <div className="kv">
                <span>接続候補</span>
                <span className="mono">{pairing.hosts.join(', ')}</span>
                <span>PC 証明書</span>
                <span className="mono" title={pairing.certFingerprint}>
                  SHA-256 {pairing.certFingerprint}
                </span>
              </div>
              <div className="input-row">
                <label>
                  <span className="sr-only">手動貼り付け用 URI</span>
                  <input className="input sm mono" value={pairing.uri} readOnly disabled={expired} />
                </label>
                <button type="button" className="btn sm" disabled={expired} onClick={() => void handleCopyUri()}>
                  URI をコピー
                </button>
              </div>
              <div>
                <button
                  type="button"
                  className="btn sm"
                  disabled={loading}
                  onClick={() => void handleGenerate()}
                >
                  {loading ? '生成中...' : '再発行'}
                </button>
              </div>
            </div>
          </div>
        </Card>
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
