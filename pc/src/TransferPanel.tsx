import React, { useRef, useState } from 'react';
import type { LinkFlowStateSnapshot, TransferRecord } from '../electron/types';
import { FEATURES } from './edition';
import { PairingCard } from './PairingCard';
import { Icon, type IconName } from './ui/Icon';
import { formatClock } from './ui/format';
import { Pill } from './ui/parts';
import { useToast } from './ui/Toast';

interface TransferPanelProps {
  state: LinkFlowStateSnapshot;
  /** 端末を追加するために QR を出している */
  addingDevice: boolean;
  onStateChange: (snapshot: LinkFlowStateSnapshot) => void;
  onCancelAdding: () => void;
}

const KIND_LABELS: Record<string, string> = {
  photo: '写真',
  file: 'ファイル',
  apk: 'APK',
  url: 'URL'
};

function historyIcon(item: TransferRecord): IconName {
  return item.direction === 'send' ? 'up' : 'down';
}

/** 履歴 1 行の説明（スマホへ送信・端末名・種類・時刻・失敗の理由） */
export function describeHistory(item: TransferRecord): string {
  return [
    item.direction === 'send' ? 'スマホへ送信' : 'スマホから受信',
    item.deviceName,
    KIND_LABELS[item.kind] ?? item.kind,
    formatClock(item.timestamp),
    item.detail
  ]
    .filter(Boolean)
    .join('・');
}

/** 「送る」ページ。未ペアリングのときは、ファイルを送る代わりにペアリングのカードを出す */
export const TransferPanel: React.FC<TransferPanelProps> = ({ state, addingDevice, onCancelAdding }) => {
  const { say } = useToast();
  const [dragging, setDragging] = useState(false);
  const [sending, setSending] = useState(false);
  const fileInputRef = useRef<HTMLInputElement | null>(null);
  const paired = !!state.pairedDevice;

  const sendFileObjects = async (files: FileList | File[]) => {
    const arr = Array.from(files);
    if (arr.length === 0) return;
    const paths = window.linkflow.getDropFilePaths(arr);
    if (paths.length === 0) {
      say('ファイルパスを取得できませんでした。ローカルファイルをドロップしてください。', 'err');
      return;
    }

    setSending(true);
    try {
      const results = await window.linkflow.sendFiles(paths);
      const okCount = results.filter((r) => r.status === 'success').length;
      const errCount = results.length - okCount;
      say(
        errCount === 0
          ? `${okCount} 件のファイルをスマホへ送信しました`
          : `${okCount} 件成功 / ${errCount} 件失敗しました`,
        errCount === 0 ? 'ok' : okCount === 0 ? 'err' : 'warn'
      );
    } catch (e) {
      say(e instanceof Error ? e.message : '送信中にエラーが発生しました', 'err');
    } finally {
      setSending(false);
    }
  };

  const handleDrop = (e: React.DragEvent<HTMLButtonElement>) => {
    e.preventDefault();
    setDragging(false);
    if (e.dataTransfer.files && e.dataTransfer.files.length > 0) {
      void sendFileObjects(e.dataTransfer.files);
    }
  };

  const handleDragLeave = (e: React.DragEvent<HTMLButtonElement>) => {
    // 中の要素へ移っただけのときは「離れた」扱いにしない
    if (e.relatedTarget instanceof Node && e.currentTarget.contains(e.relatedTarget)) return;
    setDragging(false);
  };

  if (!paired || addingDevice) {
    return <PairingCard state={state} onCancel={paired ? onCancelAdding : undefined} />;
  }

  return (
    <div className="stack" style={{ gap: 20 }}>
      <div className="stack" style={{ gap: 8 }}>
        <button
          type="button"
          className={`dropzone${dragging ? ' over' : ''}`}
          aria-label="ファイルを選んでスマホへ送信（ここへドロップしても送れます）"
          onClick={() => fileInputRef.current?.click()}
          onDragOver={(e) => {
            e.preventDefault();
            if (!dragging) setDragging(true);
          }}
          onDragLeave={handleDragLeave}
          onDrop={handleDrop}
        >
          <Icon name="send" size={34} strokeWidth={1.8} />
          <span className="dropzone-text">
            {sending
              ? '送信中...'
              : dragging
                ? '離すとスマホへ送信'
                : 'ここへドロップ、またはクリックしてファイルを選ぶ'}
          </span>
        </button>
        <input
          ref={fileInputRef}
          type="file"
          multiple
          aria-hidden="true"
          tabIndex={-1}
          style={{ display: 'none' }}
          onChange={(e) => {
            if (e.target.files) {
              void sendFileObjects(e.target.files);
              e.target.value = '';
            }
          }}
        />
        <div className="muted small" style={{ paddingLeft: 4 }}>
          送信先：{state.pairedDevice?.deviceName}（右上の接続表示から切り替えられます）
        </div>
        {FEATURES.betaFeatures && state.settings.adbSilentInstall && (
          <div className="muted small" style={{ paddingLeft: 4 }}>
            .apk は ADB 接続中（β版）なら自動でサイレント導入し、未接続ならワイヤレスで転送します。
          </div>
        )}
      </div>

      <section className="stack" style={{ gap: 8 }}>
        <h2 className="section-title">履歴</h2>
        <div className="list">
          {state.history.length === 0 ? (
            <div className="list-empty">まだ送受信の履歴はありません。</div>
          ) : (
            state.history.map((item) => {
              const failed = item.status !== 'success';
              const meta = describeHistory(item);
              return (
                <div key={item.id} className="list-item">
                  <span className={`list-icon${item.direction === 'receive' ? ' recv' : ''}`}>
                    <Icon name={historyIcon(item)} size={20} strokeWidth={2.1} />
                  </span>
                  <div className="list-main">
                    <div className="ellipsis" style={{ fontWeight: 600, fontSize: 15 }}>
                      {item.name}
                    </div>
                    <div className="muted small ellipsis" title={meta}>
                      {meta}
                    </div>
                  </div>
                  {failed && <Pill tone="err">失敗</Pill>}
                  {item.savedPath && item.direction === 'receive' && (
                    <button
                      type="button"
                      className="icon-btn sm bordered"
                      aria-label={`${item.name} のフォルダを開く`}
                      title="フォルダを開く"
                      onClick={() => void window.linkflow.openSavedPath(item.savedPath!)}
                    >
                      <Icon name="folder" size={17} />
                    </button>
                  )}
                </div>
              );
            })
          )}
        </div>
      </section>
    </div>
  );
};
