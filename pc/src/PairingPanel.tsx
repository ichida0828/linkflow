import React, { useEffect, useState } from 'react';
import type { LinkFlowStateSnapshot, PairingDisplayInfo } from '../electron/types';

interface PairingPanelProps {
  state: LinkFlowStateSnapshot;
  onStateChange: (snapshot: LinkFlowStateSnapshot) => void;
}

export const PairingPanel: React.FC<PairingPanelProps> = ({ state, onStateChange }) => {
  const [pairing, setPairing] = useState<PairingDisplayInfo | null>(null);
  const [loading, setLoading] = useState(false);
  const [copiedUri, setCopiedUri] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const handleGenerate = async () => {
    setLoading(true);
    setError(null);
    setCopiedUri(false);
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
    await navigator.clipboard.writeText(pairing.uri);
    setCopiedUri(true);
    setTimeout(() => setCopiedUri(false), 2000);
  };

  const handleUnpair = async () => {
    const next = await window.linkflow.unpairDevice();
    onStateChange(next);
    setPairing(null);
  };

  return (
    <div>
      {state.pairedDevice ? (
        <div className="card">
          <h2 className="card-title">ペアリング済み端末</h2>
          <div className="grid-2" style={{ marginBottom: 14 }}>
            <div>
              <div className="muted">端末名</div>
              <div style={{ fontWeight: 700, marginTop: 4 }}>{state.pairedDevice.deviceName}</div>
            </div>
            <div>
              <div className="muted">端末 ID</div>
              <div className="mono" style={{ marginTop: 4 }}>{state.pairedDevice.deviceId}</div>
            </div>
            <div>
              <div className="muted">直近の LAN IP / ポート</div>
              <div className="mono" style={{ marginTop: 4 }}>
                {state.pairedDevice.lastLanIp ?? '未検出'} : {state.pairedDevice.androidPort}
              </div>
            </div>
            <div>
              <div className="muted">Android Tailscale IP</div>
              <div className="mono" style={{ marginTop: 4 }}>
                {state.pairedDevice.tailscaleIp ?? '未設定'}
              </div>
            </div>
          </div>
          <div style={{ marginBottom: 14 }}>
            <div className="muted">Android 証明書フィンガープリント (SHA-256)</div>
            <div className="mono" style={{ marginTop: 4 }}>
              {state.pairedDevice.androidCertFingerprint}
            </div>
          </div>
          <div className="row">
            <button className="btn" onClick={() => void handleGenerate()} disabled={loading}>
              別端末用に QR を再発行
            </button>
            <button className="btn btn-danger" onClick={() => void handleUnpair()}>
              ペアリングを解除
            </button>
          </div>
        </div>
      ) : (
        <div className="card">
          <h2 className="card-title">未ペアリング</h2>
          <p className="muted" style={{ marginTop: 0 }}>
            Android 側の LinkFlow アプリで下の QR コードを読み取るか、ペアリング文字列を貼り付けてください。
          </p>
        </div>
      )}

      {error && (
        <div className="card" style={{ borderColor: 'var(--err)' }}>
          <div style={{ color: '#fca5a5' }}>{error}</div>
        </div>
      )}

      {pairing && (
        <div className="card">
          <div className="row" style={{ justifyContent: 'space-between', marginBottom: 12 }}>
            <h2 className="card-title" style={{ margin: 0 }}>QR ペアリングコード（5分間・1回限り有効）</h2>
            <button className="btn btn-primary" onClick={() => void handleGenerate()} disabled={loading}>
              {loading ? '生成中...' : '再発行'}
            </button>
          </div>

          <div className="row" style={{ alignItems: 'flex-start', flexWrap: 'wrap', gap: 20 }}>
            <div style={{ background: '#ffffff', padding: 10, borderRadius: 10 }}>
              <img src={pairing.qrDataUrl} alt="LinkFlow ペアリング QR コード" width={200} height={200} />
            </div>

            <div style={{ flex: 1, minWidth: 260 }}>
              <div className="muted">有効期限</div>
              <div style={{ marginBottom: 10 }}>
                {new Date(pairing.expiresAt).toLocaleTimeString('ja-JP')} まで
              </div>

              <div className="muted">接続候補アドレス</div>
              <div className="mono" style={{ marginBottom: 10 }}>
                {pairing.hosts.join(', ')}
              </div>

              <div className="muted">PC 証明書フィンガープリント (SHA-256)</div>
              <div className="mono" style={{ marginBottom: 12 }}>
                {pairing.certFingerprint}
              </div>

              <div className="muted">手動貼り付け用 URI</div>
              <div className="row" style={{ marginTop: 6 }}>
                <input className="input mono" value={pairing.uri} readOnly />
                <button className="btn" onClick={() => void handleCopyUri()}>
                  {copiedUri ? 'コピー済み' : 'コピー'}
                </button>
              </div>
            </div>
          </div>
        </div>
      )}
    </div>
  );
};
