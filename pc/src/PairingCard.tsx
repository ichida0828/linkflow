import React, { useEffect, useState } from 'react';
import type { LinkFlowStateSnapshot, PairingDisplayInfo } from '../electron/types';
import { Icon } from './ui/Icon';
import { formatClock, formatCountdown } from './ui/format';
import { useToast } from './ui/Toast';

interface PairingCardProps {
  state: LinkFlowStateSnapshot;
  /** 端末を追加しているときだけ渡す（やめて元の画面に戻る） */
  onCancel?: () => void;
}

/** 「送る」ページに出すペアリングのカード（QR・手順・残り時間）と、畳んだ「文字でつなぐ」 */
export const PairingCard: React.FC<PairingCardProps> = ({ state, onCancel }) => {
  const { say } = useToast();
  const [pairing, setPairing] = useState<PairingDisplayInfo | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [textOpen, setTextOpen] = useState(false);
  const [now, setNow] = useState(() => Date.now());

  const handleGenerate = async () => {
    setLoading(true);
    setError(null);
    try {
      setPairing(await window.linkflow.generatePairing());
      setNow(Date.now());
    } catch (e) {
      setError(e instanceof Error ? e.message : 'ペアリング情報の生成に失敗しました');
    } finally {
      setLoading(false);
    }
  };

  // 開いたらすぐ QR を出す
  useEffect(() => {
    void handleGenerate();
  }, []);

  // 残り時間を 1 秒ごとに更新する（期限が切れたら止める）
  const remaining = pairing ? pairing.expiresAt - now : 0;
  const expired = pairing !== null && remaining <= 0;
  useEffect(() => {
    if (!pairing || expired) return;
    const timer = setInterval(() => setNow(Date.now()), 1000);
    return () => clearInterval(timer);
  }, [pairing, expired]);

  const handleCopyUri = async () => {
    if (!pairing) return;
    try {
      await navigator.clipboard.writeText(pairing.uri);
      say('ペアリング用の URI をコピーしました');
    } catch {
      say('URI のコピーに失敗しました', 'err');
    }
  };

  const atLimit = state.devices.length >= state.maxPairedDevices;

  return (
    <div className="stack-14">
      {error && (
        <div className="banner err" role="alert">
          {error}
        </div>
      )}

      <section className="card pair-card" aria-labelledby="pair-title">
        <div className="pair-body">
          <div className={expired ? 'qr-box expired' : 'qr-box'}>
            {pairing ? (
              <img
                src={pairing.qrDataUrl}
                alt={expired ? '期限切れのペアリング QR コード' : 'LinkFlow ペアリング QR コード'}
              />
            ) : (
              <div className="qr-loading">{loading ? '作っています...' : ''}</div>
            )}
            {expired && (
              <div className="qr-expired-cover">
                <span className="qr-expired-label">期限切れ</span>
                <button type="button" className="btn sm pri" disabled={loading} onClick={() => void handleGenerate()}>
                  {loading ? '作っています...' : '新しい QR を出す'}
                </button>
              </div>
            )}
          </div>
          <div className="pair-side">
            <h2 id="pair-title" className="pair-title">
              スマホとつなぐ
            </h2>
            <ol className="steps">
              <li>
                <span className="step-no">1</span>
                <span>スマホに LinkFlow を入れて開きます</span>
              </li>
              <li>
                <span className="step-no">2</span>
                <span>スマホの「QR を読み取る」で、この QR を写します</span>
              </li>
            </ol>
            <div className="pair-timer">
              <button
                type="button"
                className="icon-btn lg"
                aria-label="QR を作り直す"
                title="QR を作り直す"
                disabled={loading || atLimit}
                onClick={() => void handleGenerate()}
              >
                <Icon name="reload" size={20} />
              </button>
              {pairing &&
                (expired ? (
                  <span className="pair-count err" role="status">
                    {formatClock(pairing.expiresAt)} に期限が切れました
                  </span>
                ) : (
                  <span className="pair-count" title={`${formatClock(pairing.expiresAt)} まで有効（1 回限り）`}>
                    <span className="sr-only">残り時間 </span>
                    {formatCountdown(remaining)}
                  </span>
                ))}
              {onCancel && (
                <button type="button" className="btn" onClick={onCancel}>
                  やめる
                </button>
              )}
            </div>
            {atLimit && (
              <div className="muted text-13">最大 {state.maxPairedDevices} 台まで登録済みです。</div>
            )}
          </div>
        </div>
      </section>

      <button
        type="button"
        className="fold-btn"
        aria-expanded={textOpen}
        onClick={() => setTextOpen((v) => !v)}
      >
        <Icon name="chevron" size={16} />
        文字でつなぐ
      </button>
      {textOpen && (
        <section className="card" aria-label="文字でつなぐ">
          <div className="text-13 muted">
            QR を読み取れないときは、下の文字列をコピーして、スマホの LinkFlow の「文字でつなぐ」に貼り付けてください。
          </div>
          <div className="input-row">
            <label>
              <span className="sr-only">手動貼り付け用 URI</span>
              <input className="input sm mono" value={pairing?.uri ?? ''} readOnly disabled={expired || !pairing} />
            </label>
            <button type="button" className="btn sm" disabled={expired || !pairing} onClick={() => void handleCopyUri()}>
              コピー
            </button>
          </div>
          {pairing && (
            <div className="kv">
              <span>接続候補</span>
              <span className="mono">{pairing.hosts.join(', ')}</span>
              <span>PC 証明書</span>
              <span className="mono" title={pairing.certFingerprint}>
                SHA-256 {pairing.certFingerprint}
              </span>
            </div>
          )}
        </section>
      )}
    </div>
  );
};
