import React, { useEffect, useState } from 'react';
import type { LinkFlowStateSnapshot, PairingDisplayInfo } from '../electron/types';
import { formatClock } from './ui/format';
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
      say('URI のコピーに失敗しました');
    }
  };

  const handleUnpair = async () => {
    const next = await window.linkflow.unpairDevice();
    onStateChange(next);
    setPairing(null);
  };

  const paired = state.pairedDevice;

  return (
    <div className="stack-14">
      {paired ? (
        <Card>
          <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
            <span
              className="status-dot"
              style={{ background: 'var(--ok)', boxShadow: '0 0 0 5px var(--ok-soft)' }}
            />
            <span style={{ fontWeight: 700, fontSize: 16 }}>{paired.deviceName} とペアリング済み</span>
          </div>
          <div className="kv">
            <span>端末 ID</span>
            <span className="mono">{paired.deviceId}</span>
            <span>LAN</span>
            <span>
              {paired.lastLanIp ?? '未検出'}:{paired.androidPort}
            </span>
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
          </div>
          <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
            <button type="button" className="btn" disabled={loading} onClick={() => void handleGenerate()}>
              別の端末用に QR を発行
            </button>
            <button type="button" className="btn danger" onClick={() => void handleUnpair()}>
              ペアリングを解除
            </button>
          </div>
        </Card>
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

      {error && (
        <div className="banner err" role="alert">
          {error}
        </div>
      )}

      {pairing && (
        <Card>
          <div style={{ display: 'flex', gap: 18, alignItems: 'center', flexWrap: 'wrap' }}>
            <div className="qr-box">
              <img src={pairing.qrDataUrl} alt="LinkFlow ペアリング QR コード" />
            </div>
            <div style={{ flex: 1, minWidth: 240, display: 'flex', flexDirection: 'column', gap: 8 }}>
              <div style={{ fontWeight: 600 }}>スマホの LinkFlow でこの QR を読み取ってください</div>
              <div className="text-13 muted">
                5 分間・1 回限り有効（{formatClock(pairing.expiresAt)} まで）
              </div>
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
                  <input className="input sm mono" value={pairing.uri} readOnly />
                </label>
                <button type="button" className="btn sm" onClick={() => void handleCopyUri()}>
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
    </div>
  );
};
