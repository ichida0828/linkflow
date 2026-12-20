import React, { useState } from 'react';
import type { ClipboardHistoryItem, LinkFlowStateSnapshot, MirroredNotificationItem } from '../electron/types';
import { FEATURES } from './edition';
import { Icon } from './ui/Icon';
import { formatClock } from './ui/format';
import { Card, Pill } from './ui/parts';
import { useToast } from './ui/Toast';

interface ClipboardNotifyPanelProps {
  state: LinkFlowStateSnapshot;
}

/** 通知は (端末, キー) で区別する（別の端末が同じキーの通知を出しても混ざらない） */
export function notificationId(item: Pick<MirroredNotificationItem, 'deviceId' | 'key'>): string {
  return `${item.deviceId ?? ''}\u0000${item.key}`;
}

/** ふだん表示する件数（新しいものから） */
export const HISTORY_PREVIEW_COUNT = 5;

/** 広げていなければ新しいものから 5 件、広げていれば全件 */
export function visibleItems<T>(items: readonly T[], expanded: boolean): readonly T[] {
  return expanded ? items : items.slice(0, HISTORY_PREVIEW_COUNT);
}

/** 6 件以上あるときだけ出す「すべて表示（N 件）」「たたむ」ボタン */
const MoreToggle: React.FC<{ total: number; expanded: boolean; onToggle: () => void; label: string }> = ({
  total,
  expanded,
  onToggle,
  label,
}) => {
  if (total <= HISTORY_PREVIEW_COUNT) return null;
  return (
    <button
      type="button"
      className="btn xs soft"
      style={{ alignSelf: 'center', marginTop: 8 }}
      aria-expanded={expanded}
      aria-label={expanded ? `${label}をたたむ` : `${label}をすべて表示`}
      onClick={onToggle}
    >
      {expanded ? 'たたむ' : `すべて表示（${total} 件）`}
    </button>
  );
};

/** 広げたときは長くなりすぎないよう、カードの中だけスクロールする */
const listStyle = (expanded: boolean): React.CSSProperties => ({
  display: 'flex',
  flexDirection: 'column',
  ...(expanded ? { maxHeight: '60vh', overflowY: 'auto' } : {}),
});

export const ClipboardNotifyPanel: React.FC<ClipboardNotifyPanelProps> = ({ state }) => {
  const { say } = useToast();
  const [clipText, setClipText] = useState('');
  const [sendingClip, setSendingClip] = useState(false);
  const [replyDrafts, setReplyDrafts] = useState<Record<string, string>>({});
  const [replyingKey, setReplyingKey] = useState<string | null>(null);
  const [clipExpanded, setClipExpanded] = useState(false);
  const [notifExpanded, setNotifExpanded] = useState(false);

  const privacyMode = state.settings.privacyMode;

  const handleSendClipboard = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!clipText.trim()) return;
    setSendingClip(true);
    try {
      await window.linkflow.sendClipboardText(clipText);
      setClipText('');
      say('スマホのクリップボードへ送信しました');
    } catch (err) {
      say(err instanceof Error ? err.message : 'クリップボード送信に失敗しました', 'err');
    } finally {
      setSendingClip(false);
    }
  };

  const handleCopyHistoryItem = async (item: ClipboardHistoryItem) => {
    try {
      if (item.kind === 'text' && item.text !== undefined) {
        await navigator.clipboard.writeText(item.text);
        say('PC のクリップボードへ再コピーしました');
      } else if (item.kind === 'image' && item.imageDataUrl) {
        const res = await fetch(item.imageDataUrl);
        const blob = await res.blob();
        await navigator.clipboard.write([new ClipboardItem({ 'image/png': blob })]);
        say('画像を PC のクリップボードへ再コピーしました');
      }
    } catch {
      say('クリップボードへのコピーに失敗しました', 'err');
    }
  };

  const handleCopyOtp = async (otpCode: string) => {
    try {
      await navigator.clipboard.writeText(otpCode);
      say(privacyMode ? '認証コードをコピーしました（コード非表示）' : `認証コード (${otpCode}) をコピーしました`);
    } catch {
      say('認証コードのコピーに失敗しました', 'err');
    }
  };

  const handleReply = async (item: MirroredNotificationItem, e: React.FormEvent) => {
    e.preventDefault();
    const text = (replyDrafts[notificationId(item)] ?? '').trim();
    if (!text) return;
    setReplyingKey(notificationId(item));
    try {
      const ok = await window.linkflow.replyNotification(item.key, text, item.deviceId);
      if (ok) {
        setReplyDrafts((prev) => ({ ...prev, [notificationId(item)]: '' }));
        say(`「${item.appName}」へ返信を送りました`);
      } else {
        say('返信の送信に失敗しました', 'err');
      }
    } catch (err) {
      say(err instanceof Error ? err.message : '返信送信エラーが発生しました', 'err');
    } finally {
      setReplyingKey(null);
    }
  };

  return (
    <div className="grid-clip">
      <Card
        title="クリップボード"
        right={
          FEATURES.betaFeatures && state.settings.clipboardSyncEnabled && state.phoneClipboardLive ? (
            <span title="ADB（β版）でつながっている間は、スマホでコピーした文字がすぐ PC に届きます">
              <Pill tone="ok">自動同期 ON・スマホから即時（β版）</Pill>
            </span>
          ) : (
            <Pill tone={state.settings.clipboardSyncEnabled ? 'ok' : 'mute'}>
              自動同期 {state.settings.clipboardSyncEnabled ? 'ON' : 'OFF'}
            </Pill>
          )
        }
      >
        <form className="input-row" onSubmit={(e) => void handleSendClipboard(e)}>
          <label>
            <span className="sr-only">スマホへ送る文字</span>
            <input
              className="input"
              placeholder="スマホへ送る文字"
              value={clipText}
              onChange={(e) => setClipText(e.target.value)}
            />
          </label>
          <button
            className="btn pri"
            type="submit"
            disabled={sendingClip || !state.pairedDevice || !clipText.trim()}
          >
            {sendingClip ? '送信中...' : 'スマホへ送信'}
          </button>
        </form>

        {state.clipboardHistory.length === 0 ? (
          <div className="list-empty">まだクリップボード同期の履歴はありません。</div>
        ) : (
          <>
          <div style={listStyle(clipExpanded)}>
            {visibleItems(state.clipboardHistory, clipExpanded).map((item) => (
              <div key={item.id} className="clip-row">
                {item.kind === 'image' && item.imageDataUrl && !privacyMode && (
                  <img className="clip-thumb" src={item.imageDataUrl} alt="クリップボードの画像" decoding="async" />
                )}
                <div className="list-main">
                  <div className="ellipsis">
                    {item.kind === 'image'
                      ? `画像（PNG・${Math.round(item.byteLength / 1024)} KB）`
                      : privacyMode
                        ? '••••••••（プライバシーモード中は隠しています）'
                        : item.text}
                  </div>
                  <div className="muted small">
                    {item.origin === 'pc' ? 'PC から' : 'スマホから'}・{formatClock(item.ts)}
                  </div>
                </div>
                <button
                  type="button"
                  className="icon-btn sm"
                  aria-label="もう一度コピー"
                  title="もう一度コピー"
                  onClick={() => void handleCopyHistoryItem(item)}
                >
                  <Icon name="copy" size={15} />
                </button>
              </div>
            ))}
          </div>
          <MoreToggle
            total={state.clipboardHistory.length}
            expanded={clipExpanded}
            onToggle={() => setClipExpanded((v) => !v)}
            label="クリップボードの履歴"
          />
          </>
        )}
      </Card>

      <Card
        title="通知"
        right={
          <>
            {!state.settings.notificationMirrorEnabled && <Pill small>受信 OFF</Pill>}
            <span className="muted small">{state.notifications.length} 件</span>
          </>
        }
      >
        {state.notifications.length === 0 ? (
          <div className="list-empty">スマホの通知はここに並びます</div>
        ) : (
          <>
          <div style={{ ...listStyle(notifExpanded), gap: 8 }}>
          {visibleItems(state.notifications, notifExpanded).map((item) => (
            <div key={notificationId(item)} className="notif">
              <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                <span className="app-badge" aria-hidden="true">
                  {(item.appName || '?').slice(0, 1).toUpperCase()}
                </span>
                <span className="muted small ellipsis" style={{ flex: 1 }}>
                  {item.appName}・{formatClock(item.postedAt)}
                  {state.devices.length >= 2 && item.deviceName ? `・${item.deviceName}` : ''}
                </span>
                <button
                  type="button"
                  className="icon-btn xs"
                  aria-label="この通知を消去"
                  title="消去"
                  onClick={() => void window.linkflow.dismissNotification(item.key, item.deviceId)}
                >
                  <Icon name="x" size={14} strokeWidth={2.2} />
                </button>
              </div>
              <div>
                <div style={{ fontWeight: 600 }}>
                  {privacyMode ? '[プライバシーモード]' : item.title || '通知'}
                </div>
                <div className="muted text-13">
                  {privacyMode ? '新しい通知があります（本文は隠しています）' : item.text}
                </div>
              </div>
              {item.otpCode && (
                <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                  <span className="otp-code">{privacyMode ? '••••••' : item.otpCode}</span>
                  <button
                    type="button"
                    className="btn xs soft"
                    onClick={() => void handleCopyOtp(item.otpCode!)}
                  >
                    コードをコピー
                  </button>
                </div>
              )}
              {item.canReply && !privacyMode && (
                <form className="input-row" style={{ gap: 6 }} onSubmit={(e) => void handleReply(item, e)}>
                  <label>
                    <span className="sr-only">{item.appName} への返信</span>
                    <input
                      className="input sm"
                      placeholder="返信を入力"
                      value={replyDrafts[notificationId(item)] ?? ''}
                      onChange={(e) => setReplyDrafts((prev) => ({ ...prev, [notificationId(item)]: e.target.value }))}
                    />
                  </label>
                  <button
                    className="btn sm"
                    type="submit"
                    disabled={replyingKey === notificationId(item) || !(replyDrafts[notificationId(item)] ?? '').trim()}
                  >
                    {replyingKey === notificationId(item) ? '送信中...' : '返信'}
                  </button>
                </form>
              )}
            </div>
          ))}
          </div>
          <MoreToggle
            total={state.notifications.length}
            expanded={notifExpanded}
            onToggle={() => setNotifExpanded((v) => !v)}
            label="通知"
          />
          </>
        )}
      </Card>
    </div>
  );
};
