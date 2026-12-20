import React, { useRef, useState } from 'react';
import type { CameraScanMode } from '../electron/protocol';
import type { LinkFlowStateSnapshot, TransferRecord } from '../electron/types';
import { FEATURES } from './edition';
import { Icon, type IconName } from './ui/Icon';
import { formatClock } from './ui/format';
import { Card, Pill } from './ui/parts';
import { useToast } from './ui/Toast';

interface TransferPanelProps {
  state: LinkFlowStateSnapshot;
}

const SCAN_BUTTONS: ReadonlyArray<{ mode: CameraScanMode; label: string; icon: IconName }> = [
  { mode: 'document_pdf', label: '書類 PDF', icon: 'doc' },
  { mode: 'document_bw', label: '白黒くっきり', icon: 'contrast' },
  { mode: 'photo', label: 'そのまま撮影', icon: 'camera' }
];

const KIND_LABELS: Record<string, string> = {
  photo: '写真',
  file: 'ファイル',
  apk: 'APK',
  url: 'URL'
};

function historyIcon(item: TransferRecord): IconName {
  if (item.kind === 'url') return 'link';
  return item.direction === 'send' ? 'up' : 'down';
}

export const TransferPanel: React.FC<TransferPanelProps> = ({ state }) => {
  const { say } = useToast();
  const [dragging, setDragging] = useState(false);
  const [sending, setSending] = useState(false);
  const [scanRequesting, setScanRequesting] = useState(false);
  const [urlInput, setUrlInput] = useState('');
  const [togglingFind, setTogglingFind] = useState(false);
  const fileInputRef = useRef<HTMLInputElement | null>(null);
  const paired = !!state.pairedDevice;

  // 「スマホを鳴らして探す」。Store 版では「スマホ操作」タブが無いので、こちらに置く
  const handleToggleFindPhone = async () => {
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

  const handleRequestScan = async (mode: CameraScanMode) => {
    setScanRequesting(true);
    try {
      const res = await window.linkflow.requestCameraScan(mode);
      const viaLabel = res.via === 'ws' ? 'WebSocket' : 'HTTPS';
      say(`撮影リクエストを送信しました（${viaLabel} / 待機中...）`, 'info');
    } catch (e) {
      say(e instanceof Error ? e.message : 'スキャン要求の送信に失敗しました', 'err');
    } finally {
      setScanRequesting(false);
    }
  };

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

  const handlePickFiles = () => {
    if (!paired) {
      say('先にスマホとペアリングしてください', 'warn');
      return;
    }
    fileInputRef.current?.click();
  };

  const handleSendUrl = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!urlInput.trim()) return;
    setSending(true);
    try {
      const rec = await window.linkflow.sendUrl(urlInput);
      if (rec.status === 'success') {
        say('スマホのブラウザで開きました');
        setUrlInput('');
      } else {
        say(rec.detail ?? 'URL 送信に失敗しました', 'err');
      }
    } catch (err) {
      say(err instanceof Error ? err.message : 'URL 送信に失敗しました', 'err');
    } finally {
      setSending(false);
    }
  };

  const scan = state.latestScanResult;

  return (
    <div className="stack">
      <div>
        <button
          type="button"
          className={`dropzone${dragging ? ' over' : ''}`}
          aria-label="ファイルを選んでスマホへ送信（ここへドロップしても送れます）"
          onClick={handlePickFiles}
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
        {FEATURES.betaFeatures && state.settings.adbSilentInstall && (
          <div className="muted small" style={{ marginTop: 6, paddingLeft: 4 }}>
            .apk は ADB 接続中（β版）なら自動でサイレント導入し、未接続ならワイヤレスで転送します。
          </div>
        )}
        {state.devices.length >= 2 && state.pairedDevice && (
          <div className="muted small" style={{ marginTop: 6, paddingLeft: 4 }}>
            送信先: {state.pairedDevice.deviceName}（右上の接続表示から切り替えられます）
          </div>
        )}
      </div>

      <div className="grid-transfer">
        <Card title="URL をスマホで開く">
          <form className="input-row" onSubmit={(e) => void handleSendUrl(e)}>
            <label>
              <span className="sr-only">開く URL（http:// または https://）</span>
              <input
                className="input"
                type="url"
                placeholder="https://"
                value={urlInput}
                onChange={(e) => setUrlInput(e.target.value)}
              />
            </label>
            <button
              className="btn pri"
              type="submit"
              disabled={sending || !paired || !urlInput.trim()}
            >
              <Icon name="device" size={16} />
              スマホで開く
            </button>
          </form>
        </Card>

        <Card
          title="スマホで書類スキャン"
          right={state.pendingScanRequestId ? <Pill tone="pri">スマホで撮影待ち</Pill> : undefined}
        >
          <div className="scan-grid">
            {SCAN_BUTTONS.map((b) => (
              <button
                key={b.mode}
                type="button"
                className="scan-btn"
                disabled={scanRequesting || !paired}
                onClick={() => void handleRequestScan(b.mode)}
              >
                <Icon name={b.icon} size={20} strokeWidth={1.9} />
                {b.label}
              </button>
            ))}
          </div>
          {scan && (
            <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
              <div className="list-main">
                <div className="text-13 ellipsis" style={{ fontWeight: 600 }}>
                  最新スキャン: {scan.fileName}
                </div>
                <div className="muted small ellipsis" title={scan.savedPath}>
                  {formatClock(scan.receivedAt)}・{scan.savedPath}
                </div>
              </div>
              <button
                type="button"
                className="btn xs"
                onClick={() => void window.linkflow.openSavedPath(scan.savedPath)}
              >
                保存先を開く
              </button>
            </div>
          )}
        </Card>
      </div>

      {FEATURES.findPhoneInTransferTab && (
        <Card title="スマホ">
          <button
            type="button"
            className={`btn lg${state.findPhoneActive ? ' danger' : ''}`}
            disabled={!state.pairedDevice || togglingFind}
            onClick={() => void handleToggleFindPhone()}
          >
            <Icon name="bell" />
            {togglingFind ? '送信中...' : state.findPhoneActive ? '鳴動を止める' : 'スマホを鳴らして探す'}
          </button>
        </Card>
      )}

      <section style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
        <h2 className="section-title">履歴</h2>
        <div className="list">
          {state.history.length === 0 ? (
            <div className="list-empty">まだ送受信の履歴はありません。</div>
          ) : (
            state.history.map((item) => {
              const failed = item.status !== 'success';
              const meta = [
                item.direction === 'send' ? 'スマホへ送信' : 'スマホから受信',
                state.devices.length >= 2 ? item.deviceName : undefined,
                KIND_LABELS[item.kind] ?? item.kind,
                formatClock(item.timestamp),
                item.detail
              ]
                .filter(Boolean)
                .join('・');
              return (
                <div key={item.id} className="list-item">
                  <span className={`list-icon${item.direction === 'receive' ? ' recv' : ''}`}>
                    <Icon name={historyIcon(item)} size={17} strokeWidth={2.1} />
                  </span>
                  <div className="list-main">
                    <div className="ellipsis" style={{ fontWeight: 600 }}>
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
                      className="icon-btn sm"
                      aria-label={`${item.name} の保存先を開く`}
                      title="保存先を開く"
                      onClick={() => void window.linkflow.openSavedPath(item.savedPath!)}
                    >
                      <Icon name="folder" size={16} />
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
