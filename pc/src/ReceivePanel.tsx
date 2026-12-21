import React, { useEffect, useRef, useState } from 'react';
import type { CameraScanMode } from '../electron/protocol';
import type { LinkFlowStateSnapshot, ScanResultInfo, TransferRecord } from '../electron/types';
import { CardHead, ClipboardCard, NotificationsCard } from './ClipboardNotifyPanel';
import { PhotoTray } from './PhotoTray';
import { Icon, type IconName } from './ui/Icon';
import { Pill } from './ui/parts';
import { useToast } from './ui/Toast';

interface ReceivePanelProps {
  state: LinkFlowStateSnapshot;
  onTogglePrivacy: () => void;
}

const SCAN_MODES: ReadonlyArray<{ mode: CameraScanMode; label: string; icon: IconName }> = [
  { mode: 'document_pdf', label: '書類 PDF', icon: 'doc' },
  { mode: 'document_bw', label: '白黒くっきり', icon: 'contrast' },
  { mode: 'photo', label: 'そのまま撮影', icon: 'camera' }
];

export interface ReceivedFile {
  id: string;
  name: string;
  savedPath: string;
}

/** 「届いたファイル」に並べる行。受信に成功して保存先があるものを新しい順に、最新スキャンが履歴に無ければ先頭に足す */
export function receivedFiles(
  history: readonly TransferRecord[],
  latestScan: ScanResultInfo | null,
  limit = 5
): ReceivedFile[] {
  const rows: ReceivedFile[] = [];
  const seen = new Set<string>();
  const push = (file: ReceivedFile) => {
    if (seen.has(file.savedPath)) return;
    seen.add(file.savedPath);
    rows.push(file);
  };
  if (latestScan) {
    push({ id: `scan:${latestScan.savedPath}`, name: latestScan.fileName, savedPath: latestScan.savedPath });
  }
  for (const item of history) {
    if (item.direction !== 'receive' || item.status !== 'success' || !item.savedPath || item.kind === 'url') continue;
    push({ id: item.id, name: item.name, savedPath: item.savedPath });
  }
  return rows.slice(0, limit);
}

/** スマホで書類をスキャンするボタン（押すと撮り方を選ぶメニューが開く） */
const ScanMenu: React.FC<{ state: LinkFlowStateSnapshot }> = ({ state }) => {
  const { say } = useToast();
  const [open, setOpen] = useState(false);
  const [requesting, setRequesting] = useState(false);
  const rootRef = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    if (!open) return;
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setOpen(false);
    };
    const onDown = (e: MouseEvent) => {
      if (rootRef.current && !rootRef.current.contains(e.target as Node)) setOpen(false);
    };
    window.addEventListener('keydown', onKey);
    window.addEventListener('mousedown', onDown);
    return () => {
      window.removeEventListener('keydown', onKey);
      window.removeEventListener('mousedown', onDown);
    };
  }, [open]);

  const handleRequestScan = async (mode: CameraScanMode) => {
    setOpen(false);
    setRequesting(true);
    try {
      const res = await window.linkflow.requestCameraScan(mode);
      const viaLabel = res.via === 'ws' ? 'WebSocket' : 'HTTPS';
      say(`撮影リクエストを送信しました（${viaLabel} / 待機中...）`, 'info');
    } catch (e) {
      say(e instanceof Error ? e.message : 'スキャン要求の送信に失敗しました', 'err');
    } finally {
      setRequesting(false);
    }
  };

  return (
    <div className="menu-root" ref={rootRef}>
      <button
        type="button"
        className="icon-btn lg bordered"
        aria-label="スマホで書類をスキャン"
        title="スマホで書類をスキャン"
        aria-haspopup="menu"
        aria-expanded={open}
        disabled={requesting || !state.pairedDevice}
        onClick={() => setOpen((v) => !v)}
      >
        <Icon name="camera" size={19} />
      </button>
      {open && (
        <div className="menu" role="menu" aria-label="撮り方を選ぶ">
          {SCAN_MODES.map((m, i) => (
            <button
              key={m.mode}
              type="button"
              role="menuitem"
              className="menu-item"
              autoFocus={i === 0}
              onClick={() => void handleRequestScan(m.mode)}
            >
              <Icon name={m.icon} size={18} strokeWidth={1.9} />
              {m.label}
            </button>
          ))}
        </div>
      )}
    </div>
  );
};

/** 「受け取る」ページ: 写真の帯・通知・スマホでコピーした文字・届いたファイル */
export const ReceivePanel: React.FC<ReceivePanelProps> = ({ state, onTogglePrivacy }) => {
  const { say } = useToast();
  const [photosExpanded, setPhotosExpanded] = useState(false);
  const [reloadTick, setReloadTick] = useState(0);
  const files = receivedFiles(state.history, state.latestScanResult);

  const openFile = async (file: ReceivedFile) => {
    try {
      const ok = await window.linkflow.openReceivedFile(file.savedPath);
      if (!ok) say('ファイルを開けませんでした（移動または削除された可能性があります）', 'warn');
    } catch (e) {
      say(e instanceof Error ? e.message : 'ファイルを開けませんでした', 'err');
    }
  };

  const openFolder = async () => {
    try {
      const ok = await window.linkflow.openDownloadsFolder();
      if (!ok) say('フォルダを開けませんでした', 'warn');
    } catch (e) {
      say(e instanceof Error ? e.message : 'フォルダを開けませんでした', 'err');
    }
  };

  return (
    <div className="stack" style={{ gap: 20 }}>
      <section className="stack" style={{ gap: 8 }} aria-label="スマホの写真">
        <div className="rcard-head">
          <span className="rcard-icon" role="img" aria-label="スマホの写真" title="スマホの写真">
            <Icon name="photos" size={22} />
          </span>
          {state.pendingScanRequestId && <Pill tone="pri">スマホで撮影待ち</Pill>}
          <div className="rcard-head-right">
            <button
              type="button"
              className="icon-btn lg"
              aria-label="写真を再読み込み"
              title="写真を再読み込み"
              onClick={() => setReloadTick((n) => n + 1)}
            >
              <Icon name="reload" size={19} />
            </button>
            <ScanMenu state={state} />
            <button
              type="button"
              className="icon-btn lg"
              aria-label={photosExpanded ? '写真をたたむ' : 'すべて見る'}
              title={photosExpanded ? '写真をたたむ' : 'すべて見る'}
              aria-expanded={photosExpanded}
              onClick={() => setPhotosExpanded((v) => !v)}
            >
              <span className={`flip${photosExpanded ? ' on' : ''}`}>
                <Icon name="chevronDown" size={19} />
              </span>
            </button>
          </div>
        </div>
        <PhotoTray state={state} reloadSignal={reloadTick} expanded={photosExpanded} />
      </section>

      <div className="receive-grid">
        <NotificationsCard state={state} onTogglePrivacy={onTogglePrivacy} />
        <div className="stack" style={{ gap: 16, minWidth: 0 }}>
          <ClipboardCard state={state} />
          <section className="card rcard" aria-label="届いたファイル">
            <CardHead icon="folder" label="届いたファイル">
              <button
                type="button"
                className="icon-btn bordered"
                aria-label="フォルダを開く"
                title="フォルダを開く"
                onClick={() => void openFolder()}
              >
                <Icon name="folder" size={18} />
              </button>
            </CardHead>
            {files.length === 0 ? (
              <div className="list-empty">スマホから届いたファイルがここに並びます</div>
            ) : (
              <div className="stack" style={{ gap: 8 }}>
                {files.map((file) => (
                  <div key={file.id} className="file-row">
                    <span className="list-icon recv" aria-hidden="true">
                      <Icon name="doc" size={20} />
                    </span>
                    <span className="file-name ellipsis" title={file.name}>
                      {file.name}
                    </span>
                    <button
                      type="button"
                      className="icon-btn bordered"
                      aria-label={`${file.name} を開く`}
                      title="開く"
                      onClick={() => void openFile(file)}
                    >
                      <Icon name="external" size={18} />
                    </button>
                  </div>
                ))}
              </div>
            )}
          </section>
        </div>
      </div>
    </div>
  );
};
