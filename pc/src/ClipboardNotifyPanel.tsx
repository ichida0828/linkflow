import React, { useState } from 'react';
import type { ClipboardHistoryItem, LinkFlowStateSnapshot, MirroredNotificationItem } from '../electron/types';

interface ClipboardNotifyPanelProps {
  state: LinkFlowStateSnapshot;
}

export const ClipboardNotifyPanel: React.FC<ClipboardNotifyPanelProps> = ({ state }) => {
  const [clipText, setClipText] = useState('');
  const [sendingClip, setSendingClip] = useState(false);
  const [togglingFind, setTogglingFind] = useState(false);
  const [feedback, setFeedback] = useState<string | null>(null);
  const [replyDrafts, setReplyDrafts] = useState<Record<string, string>>({});
  const [replyingKey, setReplyingKey] = useState<string | null>(null);

  const privacyMode = state.settings.privacyMode;

  const showToast = (msg: string) => {
    setFeedback(msg);
    setTimeout(() => {
      setFeedback((prev) => (prev === msg ? null : prev));
    }, 3000);
  };

  const handleTogglePrivacy = async () => {
    const next = await window.linkflow.togglePrivacyMode();
    showToast(next.privacyMode ? 'プライバシーモードを有効にしました' : 'プライバシーモードを解除しました');
  };

  const handleToggleFindPhone = async () => {
    setTogglingFind(true);
    try {
      const active = await window.linkflow.toggleFindPhone();
      showToast(active ? 'スマホを鳴動させています' : 'スマホの鳴動を停止しました');
    } catch (e) {
      showToast(e instanceof Error ? e.message : 'スマホの鳴動操作に失敗しました');
    } finally {
      setTogglingFind(false);
    }
  };

  const handleSendClipboard = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!clipText.trim()) return;
    setSendingClip(true);
    try {
      await window.linkflow.sendClipboardText(clipText);
      setClipText('');
      showToast('テキストをスマホのクリップボードへ送信しました');
    } catch (err) {
      showToast(err instanceof Error ? err.message : 'クリップボード送信に失敗しました');
    } finally {
      setSendingClip(false);
    }
  };

  const handleCopyHistoryItem = async (item: ClipboardHistoryItem) => {
    try {
      if (item.kind === 'text' && item.text !== undefined) {
        await navigator.clipboard.writeText(item.text);
        showToast('履歴テキストを PC クリップボードへ再コピーしました');
      } else if (item.kind === 'image' && item.imageDataUrl) {
        const res = await fetch(item.imageDataUrl);
        const blob = await res.blob();
        await navigator.clipboard.write([new ClipboardItem({ 'image/png': blob })]);
        showToast('履歴画像を PC クリップボードへ再コピーしました');
      }
    } catch {
      showToast('クリップボードへのコピーに失敗しました');
    }
  };

  const handleCopyOtp = async (otpCode: string) => {
    try {
      await navigator.clipboard.writeText(otpCode);
      showToast(
        privacyMode
          ? '認証コードをコピーしました（コード非表示）'
          : `認証コード (${otpCode}) をコピーしました`
      );
    } catch {
      showToast('認証コードのコピーに失敗しました');
    }
  };

  const handleReply = async (item: MirroredNotificationItem, e: React.FormEvent) => {
    e.preventDefault();
    const text = (replyDrafts[item.key] ?? '').trim();
    if (!text) return;
    setReplyingKey(item.key);
    try {
      const ok = await window.linkflow.replyNotification(item.key, text);
      if (ok) {
        setReplyDrafts((prev) => ({ ...prev, [item.key]: '' }));
        showToast(`「${item.appName}」へ返信を送信しました`);
      } else {
        showToast('返信の送信に失敗しました');
      }
    } catch (err) {
      showToast(err instanceof Error ? err.message : '返信送信エラーが発生しました');
    } finally {
      setReplyingKey(null);
    }
  };

  return (
    <div>
      {/* ステータス＆クイック操作カード */}
      <div className="card">
        <div className="row" style={{ justifyContent: 'space-between', flexWrap: 'wrap', gap: 12 }}>
          <div className="row" style={{ flexWrap: 'wrap', gap: 10 }}>
            <div className="pill">
              <span
                className={`pill-dot ${
                  state.deviceStatus
                    ? state.deviceStatus.batteryLevel <= 20 && !state.deviceStatus.isCharging
                      ? 'err'
                      : 'ok'
                    : ''
                }`}
              />
              {state.deviceStatus
                ? `スマホ電池: ${state.deviceStatus.batteryLevel}%${state.deviceStatus.isCharging ? '（充電中）' : ''}`
                : 'スマホ電池: 未取得'}
            </div>

            <label
              className="pill"
              style={{
                cursor: 'pointer',
                borderColor: privacyMode ? 'var(--warn)' : 'var(--border)',
                color: privacyMode ? '#fcd34d' : 'var(--text)'
              }}
            >
              <input
                type="checkbox"
                checked={privacyMode}
                onChange={() => void handleTogglePrivacy()}
                style={{ margin: 0 }}
              />
              <span>プライバシーモード {privacyMode ? 'ON' : 'OFF'}</span>
            </label>
          </div>

          <button
            className={`btn ${state.findPhoneActive ? 'btn-danger' : 'btn-primary'}`}
            disabled={!state.pairedDevice || togglingFind}
            onClick={() => void handleToggleFindPhone()}
          >
            {togglingFind
              ? '送信中...'
              : state.findPhoneActive
                ? '鳴動を止める'
                : 'スマホを鳴らして探す'}
          </button>
        </div>

        {feedback && (
          <div className="pill" style={{ marginTop: 12, borderRadius: 8 }}>
            {feedback}
          </div>
        )}
      </div>

      {/* ユニバーサルクリップボード */}
      <div className="card">
        <div className="row" style={{ justifyContent: 'space-between', marginBottom: 10 }}>
          <h2 className="card-title" style={{ margin: 0 }}>ユニバーサルクリップボード</h2>
          <span className="muted">
            自動同期: {state.settings.clipboardSyncEnabled ? 'ON (500ms 監視)' : 'OFF'}
          </span>
        </div>

        <form onSubmit={(e) => void handleSendClipboard(e)} style={{ marginBottom: 14 }}>
          <div className="row">
            <input
              className="input"
              placeholder="スマホへ送るテキストを入力..."
              value={clipText}
              onChange={(e) => setClipText(e.target.value)}
            />
            <button
              className="btn btn-primary"
              type="submit"
              disabled={sendingClip || !state.pairedDevice || !clipText.trim()}
            >
              {sendingClip ? '送信中...' : 'スマホへ送信'}
            </button>
          </div>
        </form>

        <div className="muted" style={{ marginBottom: 8 }}>クリップボード履歴（最新 20 件・クリックで再コピー）</div>
        {state.clipboardHistory.length === 0 ? (
          <div className="muted">まだクリップボード同期の履歴はありません。</div>
        ) : (
          <div className="history-list">
            {state.clipboardHistory.map((item) => (
              <div
                key={item.id}
                className="history-item"
                style={{ cursor: 'pointer' }}
                onClick={() => void handleCopyHistoryItem(item)}
                title="クリックで PC クリップボードへ再コピー"
              >
                <div style={{ minWidth: 0, flex: 1 }}>
                  <div className="row" style={{ gap: 8 }}>
                    <span className="pill" style={{ padding: '2px 8px' }}>
                      {item.origin === 'pc' ? 'PC → スマホ' : 'スマホ → PC'} / {item.kind === 'image' ? '画像' : 'テキスト'}
                    </span>
                    <span className="muted">{new Date(item.ts).toLocaleTimeString('ja-JP')}</span>
                  </div>
                  {item.kind === 'text' ? (
                    <div
                      style={{
                        marginTop: 6,
                        overflow: 'hidden',
                        textOverflow: 'ellipsis',
                        whiteSpace: 'nowrap'
                      }}
                    >
                      {privacyMode ? '••••••••（プライバシーモード中非表示）' : item.text}
                    </div>
                  ) : (
                    <div className="row" style={{ marginTop: 6 }}>
                      {item.imageDataUrl && !privacyMode && (
                        <img
                          src={item.imageDataUrl}
                          alt="クリップボード画像"
                          style={{ width: 48, height: 48, objectFit: 'cover', borderRadius: 6 }}
                        />
                      )}
                      <span className="muted">PNG 画像 ({Math.round(item.byteLength / 1024)} KB)</span>
                    </div>
                  )}
                </div>
                <button
                  className="btn"
                  type="button"
                  onClick={(e) => {
                    e.stopPropagation();
                    void handleCopyHistoryItem(item);
                  }}
                >
                  再コピー
                </button>
              </div>
            ))}
          </div>
        )}
      </div>

      {/* 通知ミラーリング */}
      <div className="card">
        <div className="row" style={{ justifyContent: 'space-between', marginBottom: 10 }}>
          <h2 className="card-title" style={{ margin: 0 }}>スマホ通知ミラーリング</h2>
          <span className="muted">
            受信: {state.settings.notificationMirrorEnabled ? 'ON' : 'OFF'} / 件数: {state.notifications.length}
          </span>
        </div>

        {state.notifications.length === 0 ? (
          <div className="muted">現在表示できるスマホ通知はありません。</div>
        ) : (
          <div className="history-list">
            {state.notifications.map((item) => (
              <div
                key={item.key}
                className="history-item"
                style={{ flexDirection: 'column', alignItems: 'stretch', gap: 8 }}
              >
                <div className="row" style={{ justifyContent: 'space-between' }}>
                  <div className="row" style={{ gap: 8, minWidth: 0 }}>
                    <span className="pill" style={{ padding: '2px 8px' }}>{item.appName}</span>
                    <strong
                      style={{
                        overflow: 'hidden',
                        textOverflow: 'ellipsis',
                        whiteSpace: 'nowrap'
                      }}
                    >
                      {privacyMode ? '[プライバシーモード]' : item.title || '通知'}
                    </strong>
                  </div>
                  <div className="row" style={{ gap: 6 }}>
                    <span className="muted">{new Date(item.postedAt).toLocaleTimeString('ja-JP')}</span>
                    <button
                      className="btn"
                      type="button"
                      onClick={() => void window.linkflow.dismissNotification(item.key)}
                    >
                      消去
                    </button>
                  </div>
                </div>

                <div style={{ fontSize: 13, color: privacyMode ? 'var(--muted)' : 'var(--text)' }}>
                  {privacyMode ? '[プライバシーモード] 新しい通知があります（本文は非表示）' : item.text}
                </div>

                {item.otpCode && (
                  <div className="row" style={{ justifyContent: 'space-between', flexWrap: 'wrap' }}>
                    <span
                      className="pill"
                      style={{ borderColor: 'var(--accent)', color: '#93c5fd' }}
                    >
                      認証コード (OTP): <strong className="mono">{privacyMode ? '••••••' : item.otpCode}</strong>
                    </span>
                    <button
                      className="btn btn-primary"
                      type="button"
                      onClick={() => void handleCopyOtp(item.otpCode!)}
                    >
                      OTP をコピー
                    </button>
                  </div>
                )}

                {item.canReply && !privacyMode && (
                  <form className="row" onSubmit={(e) => void handleReply(item, e)}>
                    <input
                      className="input"
                      placeholder={`${item.appName} に簡易返信...`}
                      value={replyDrafts[item.key] ?? ''}
                      onChange={(e) =>
                        setReplyDrafts((prev) => ({ ...prev, [item.key]: e.target.value }))
                      }
                    />
                    <button
                      className="btn"
                      type="submit"
                      disabled={replyingKey === item.key || !(replyDrafts[item.key] ?? '').trim()}
                    >
                      {replyingKey === item.key ? '送信中...' : '返信'}
                    </button>
                  </form>
                )}
              </div>
            ))}
          </div>
        )}
      </div>
    </div>
  );
};
