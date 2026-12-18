import React, { useEffect, useState } from 'react';
import type { TransportType } from '../../electron/protocol';
import type { FeedbackPreview } from '../../electron/feedback';
import { describeRoute } from '../ui/format';
import { Field } from '../ui/parts';
import { useToast } from '../ui/Toast';
import { SetCard, SetItem, ToggleItem } from './SettingsParts';

/** 本文の最大文字数・連絡先の最大文字数（electron/feedback.ts と同じ値） */
const MESSAGE_MAX = 4000;
const CONTACT_MAX = 200;

/** 画面に出す「版・端末」の 1 行（例: LinkFlow 2.1.0（Git 版）・Windows 10.0.26300・x64） */
export function formatDeviceInfoLine(preview: FeedbackPreview): string {
  const info = preview.deviceInfo;
  const edition = info.edition === 'store' ? 'Store 版' : 'Git 版';
  return `LinkFlow ${info.appVersion}（${edition}）・${info.os}・${info.device}`;
}

/** 画面に出す接続の状態（例: クラウド中継） */
export function formatTransportLabel(transport: string): string {
  if (transport === 'none') return '未接続';
  return describeRoute(true, transport as TransportType).short;
}

/* ---------- ご意見を送る ---------- */
export const FeedbackDetail: React.FC = () => {
  const { say } = useToast();
  const [message, setMessage] = useState('');
  const [contact, setContact] = useState('');
  const [withDevice, setWithDevice] = useState(true);
  const [withConn, setWithConn] = useState(true);
  const [preview, setPreview] = useState<FeedbackPreview | null>(null);
  const [sending, setSending] = useState(false);
  const [notice, setNotice] = useState<{ ok: boolean; text: string } | null>(null);

  useEffect(() => {
    let alive = true;
    window.linkflow
      .getFeedbackPreview()
      .then((p) => {
        if (alive) setPreview(p);
      })
      .catch(() => undefined);
    return () => {
      alive = false;
    };
  }, []);

  const trimmed = message.trim();
  const canSend = trimmed.length > 0 && !sending;

  const handleSend = async () => {
    if (!canSend) return;
    setSending(true);
    setNotice(null);
    try {
      const result = await window.linkflow.sendFeedback({
        message,
        contact,
        includeDeviceInfo: withDevice,
        includeConnection: withConn
      });
      if (result.ok) {
        setMessage('');
        setNotice({ ok: true, text: '送りました。ありがとうございます' });
        say('送りました。ありがとうございます');
      } else {
        setNotice({ ok: false, text: result.message });
      }
    } catch {
      setNotice({ ok: false, text: '送れませんでした。時間をおいてもう一度お試しください' });
    } finally {
      setSending(false);
    }
  };

  return (
    <div className="stack-14">
      <SetCard>
        <SetItem label="ご意見・ご要望・不具合" desc="気づいたことを自由に書いてください。">
          <label>
            <span className="sr-only">ご意見の本文</span>
            <textarea
              className="input feedback-text"
              rows={6}
              maxLength={MESSAGE_MAX}
              value={message}
              disabled={sending}
              placeholder="例: ○○のときに△△になります"
              onChange={(e) => setMessage(e.target.value)}
            />
          </label>
          <div className="set-item-desc feedback-count" aria-live="polite">
            {message.length} / {MESSAGE_MAX} 文字
          </div>
        </SetItem>
        <SetItem
          label="連絡先（任意）"
          desc="返事がほしいときだけ、メールアドレスなどを書いてください"
        >
          <Field
            label="連絡先"
            small
            value={contact}
            maxLength={CONTACT_MAX}
            disabled={sending}
            onChange={(e) => setContact(e.target.value)}
          />
        </SetItem>
        <ToggleItem
          label="アプリの版・端末の情報を付ける"
          desc={preview ? formatDeviceInfoLine(preview) : '読み込み中…'}
          checked={withDevice}
          onChange={setWithDevice}
          disabled={sending}
        />
        <ToggleItem
          label="接続の状態を付ける"
          desc={preview ? formatTransportLabel(preview.transport) : '読み込み中…'}
          checked={withConn}
          onChange={setWithConn}
          disabled={sending}
        />
      </SetCard>
      <p className="set-item-desc">送った内容は開発者だけが読みます。IP アドレスや端末 ID は送りません。</p>
      <div className="input-row">
        <button
          type="button"
          className="btn pri"
          disabled={!canSend}
          onClick={() => void handleSend()}
        >
          {sending ? '送っています…' : '送る'}
        </button>
      </div>
      {notice && (
        <div
          role={notice.ok ? 'status' : 'alert'}
          className="set-item-desc"
          style={{ color: notice.ok ? 'var(--ink)' : 'var(--err-text)' }}
        >
          {notice.text}
        </div>
      )}
    </div>
  );
};
