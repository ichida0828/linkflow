import React, { useState } from 'react';
import type { ClipboardHistoryItem, LinkFlowStateSnapshot, MirroredNotificationItem } from '../electron/types';
import { Icon } from './ui/Icon';
import { formatClock } from './ui/format';
import { Pill } from './ui/parts';
import { useToast } from './ui/Toast';

/** 通知は (端末, キー) で区別する（別の端末が同じキーの通知を出しても混ざらない） */
export function notificationId(item: Pick<MirroredNotificationItem, 'deviceId' | 'key'>): string {
  return `${item.deviceId ?? ''}\u0000${item.key}`;
}

/** クリップボード履歴をふだん表示する件数（新しいものから） */
export const HISTORY_PREVIEW_COUNT = 5;

/** 通知をふだん表示する件数。残りは「+N」で広げる */
export const NOTIFICATION_PREVIEW_COUNT = 2;

/** 広げていなければ新しいものから count 件、広げていれば全件 */
export function visibleItems<T>(
  items: readonly T[],
  expanded: boolean,
  count: number = HISTORY_PREVIEW_COUNT
): readonly T[] {
  return expanded ? items : items.slice(0, count);
}

/** スマホでコピーした文字の履歴（PC でコピーしたものは含めない） */
export function phoneClipboardItems(history: readonly ClipboardHistoryItem[]): ClipboardHistoryItem[] {
  return history.filter((item) => item.origin !== 'pc');
}

/** 広げたときは長くなりすぎないよう、カードの中だけスクロールする */
const listStyle = (expanded: boolean): React.CSSProperties => ({
  display: 'flex',
  flexDirection: 'column',
  ...(expanded ? { maxHeight: '60vh', overflowY: 'auto' } : {})
});

/** カードの見出し行（アイコンだけで名前は aria-label / title） */
const CardHead: React.FC<{
  icon: 'bell' | 'clip' | 'folder';
  label: string;
  count?: number;
  children?: React.ReactNode;
}> = ({ icon, label, count, children }) => (
  <div className="rcard-head">
    <span className="rcard-icon" role="img" aria-label={label} title={label}>
      <Icon name={icon} size={22} />
    </span>
    {count !== undefined && <span className="rcard-count">{count}</span>}
    <div className="rcard-head-right">{children}</div>
  </div>
);

export { CardHead };

interface CardProps {
  state: LinkFlowStateSnapshot;
}

/** 左の「通知」カード */
export const NotificationsCard: React.FC<CardProps & { onTogglePrivacy: () => void }> = ({
  state,
  onTogglePrivacy
}) => {
  const { say } = useToast();
  const [replyDrafts, setReplyDrafts] = useState<Record<string, string>>({});
  const [replyingKey, setReplyingKey] = useState<string | null>(null);
  const [expanded, setExpanded] = useState(false);
  const privacyMode = state.settings.privacyMode;
  const total = state.notifications.length;
  const rest = total - NOTIFICATION_PREVIEW_COUNT;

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
    <section className="card rcard" aria-label="通知">
      <CardHead icon="bell" label="通知" count={total}>
        {!state.settings.notificationMirrorEnabled && <Pill small>受信 OFF</Pill>}
        <button
          type="button"
          className={`icon-btn sm bordered${privacyMode ? ' on' : ''}`}
          aria-pressed={privacyMode}
          aria-label="プライバシーモード（通知の本文と認証コードを隠す）"
          title="プライバシーモード：通知の本文と認証コードを隠します"
          onClick={onTogglePrivacy}
        >
          <Icon name="privacy" size={17} />
        </button>
      </CardHead>

      {total === 0 ? (
        <div className="list-empty">スマホの通知はここに並びます</div>
      ) : (
        <>
          <div style={{ ...listStyle(expanded), gap: 8 }}>
            {visibleItems(state.notifications, expanded, NOTIFICATION_PREVIEW_COUNT).map((item) => (
              <div key={notificationId(item)} className="notif">
                <div className="notif-head">
                  <span className="app-badge" aria-hidden="true">
                    {(item.appName || '?').slice(0, 1).toUpperCase()}
                  </span>
                  <span className="notif-title ellipsis" title={`${item.appName}・${formatClock(item.postedAt)}`}>
                    {privacyMode ? item.appName || '通知' : item.title || item.appName || '通知'}
                  </span>
                  <button
                    type="button"
                    className="icon-btn xs"
                    aria-label="この通知を消す"
                    title="この通知を消す"
                    onClick={() => void window.linkflow.dismissNotification(item.key, item.deviceId)}
                  >
                    <Icon name="x" size={16} strokeWidth={2.2} />
                  </button>
                </div>
                <span className="notif-text">
                  {privacyMode ? '新しい通知があります（本文は隠しています）' : item.text}
                </span>
                {state.devices.length >= 2 && item.deviceName && (
                  <span className="muted small">{item.deviceName}</span>
                )}
                {item.otpCode && (
                  <div className="notif-otp">
                    <span className="otp-code">{privacyMode ? '••••••' : item.otpCode}</span>
                    <button
                      type="button"
                      className="icon-btn soft"
                      aria-label="コードをコピー"
                      title="コードをコピー"
                      onClick={() => void handleCopyOtp(item.otpCode!)}
                    >
                      <Icon name="copy" size={19} />
                    </button>
                  </div>
                )}
                {item.canReply && !privacyMode && (
                  <form className="notif-reply" onSubmit={(e) => void handleReply(item, e)}>
                    <label>
                      <span className="sr-only">{item.appName} への返信</span>
                      <input
                        className="input"
                        placeholder="返信"
                        value={replyDrafts[notificationId(item)] ?? ''}
                        onChange={(e) =>
                          setReplyDrafts((prev) => ({ ...prev, [notificationId(item)]: e.target.value }))
                        }
                      />
                    </label>
                    <button
                      type="submit"
                      className="icon-btn bordered"
                      aria-label="返信を送る"
                      title="返信を送る"
                      disabled={
                        replyingKey === notificationId(item) || !(replyDrafts[notificationId(item)] ?? '').trim()
                      }
                    >
                      <Icon name="up" size={19} />
                    </button>
                  </form>
                )}
              </div>
            ))}
          </div>
          {rest > 0 && !expanded && (
            <button
              type="button"
              className="btn soft block"
              aria-label="残りの通知を見る"
              title="残りの通知を見る"
              onClick={() => setExpanded(true)}
            >
              +{rest}
            </button>
          )}
          {expanded && total > NOTIFICATION_PREVIEW_COUNT && (
            <button
              type="button"
              className="btn soft block"
              aria-label="通知をたたむ"
              title="通知をたたむ"
              onClick={() => setExpanded(false)}
            >
              たたむ
            </button>
          )}
        </>
      )}
    </section>
  );
};

/** 右上の「スマホでコピーした文字」カード */
export const ClipboardCard: React.FC<CardProps> = ({ state }) => {
  const { say } = useToast();
  const [expanded, setExpanded] = useState(false);
  const privacyMode = state.settings.privacyMode;
  const items = phoneClipboardItems(state.clipboardHistory);

  const handleCopyHistoryItem = async (item: ClipboardHistoryItem) => {
    try {
      if (item.kind === 'text' && item.text !== undefined) {
        await navigator.clipboard.writeText(item.text);
        say('PC のクリップボードへコピーしました');
      } else if (item.kind === 'image' && item.imageDataUrl) {
        const res = await fetch(item.imageDataUrl);
        const blob = await res.blob();
        await navigator.clipboard.write([new ClipboardItem({ 'image/png': blob })]);
        say('画像を PC のクリップボードへコピーしました');
      }
    } catch {
      say('クリップボードへのコピーに失敗しました', 'err');
    }
  };

  return (
    <section className="card rcard" aria-label="スマホでコピーした文字">
      <CardHead icon="clip" label="スマホでコピーした文字" />
      {items.length === 0 ? (
        <div className="list-empty">スマホでコピーした文字がここに並びます</div>
      ) : (
        <>
          <div style={listStyle(expanded)}>
            {visibleItems(items, expanded).map((item) => {
              const text =
                item.kind === 'image'
                  ? `画像（PNG・${Math.round(item.byteLength / 1024)} KB）`
                  : privacyMode
                    ? '••••••••（プライバシーモード中は隠しています）'
                    : (item.text ?? '');
              return (
                <div key={item.id} className="clip-row">
                  {item.kind === 'image' && item.imageDataUrl && !privacyMode && (
                    <img className="clip-thumb" src={item.imageDataUrl} alt="クリップボードの画像" decoding="async" />
                  )}
                  <span className="clip-text ellipsis" title={privacyMode ? undefined : text}>
                    {text}
                  </span>
                  <button
                    type="button"
                    className="icon-btn bordered"
                    aria-label={privacyMode ? 'コピー' : `${text} をコピー`}
                    title="コピー"
                    onClick={() => void handleCopyHistoryItem(item)}
                  >
                    <Icon name="copy" size={19} />
                  </button>
                </div>
              );
            })}
          </div>
          {items.length > HISTORY_PREVIEW_COUNT && (
            <button
              type="button"
              className="btn xs soft"
              style={{ alignSelf: 'center', marginTop: 4 }}
              aria-expanded={expanded}
              aria-label={expanded ? 'コピーした文字をたたむ' : 'コピーした文字をすべて表示'}
              onClick={() => setExpanded((v) => !v)}
            >
              {expanded ? 'たたむ' : `すべて表示（${items.length} 件）`}
            </button>
          )}
        </>
      )}
    </section>
  );
};
