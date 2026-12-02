import React, { useRef, useState } from 'react';
import type { CameraScanMode } from '../electron/protocol';
import type { LinkFlowStateSnapshot } from '../electron/types';

interface TransferPanelProps {
  state: LinkFlowStateSnapshot;
}

export const TransferPanel: React.FC<TransferPanelProps> = ({ state }) => {
  const [dragging, setDragging] = useState(false);
  const [sending, setSending] = useState(false);
  const [scanRequesting, setScanRequesting] = useState(false);
  const [scanFeedback, setScanFeedback] = useState<string | null>(null);
  const [urlInput, setUrlInput] = useState('');
  const [feedback, setFeedback] = useState<string | null>(null);
  const fileInputRef = useRef<HTMLInputElement | null>(null);

  const handleRequestScan = async (mode: CameraScanMode) => {
    setScanRequesting(true);
    setScanFeedback(null);
    try {
      const res = await window.linkflow.requestCameraScan(mode);
      const viaLabel = res.via === 'ws' ? 'WebSocket' : 'HTTPS';
      setScanFeedback(`撮影リクエストを送信しました（${viaLabel} / 待機中...）`);
    } catch (e) {
      setScanFeedback(e instanceof Error ? e.message : 'スキャン要求の送信に失敗しました');
    } finally {
      setScanRequesting(false);
    }
  };

  const sendFileObjects = async (files: FileList | File[]) => {
    const arr = Array.from(files);
    if (arr.length === 0) return;
    const paths = window.linkflow.getDropFilePaths(arr);
    if (paths.length === 0) {
      setFeedback('ファイルパスを取得できませんでした。ローカルファイルをドロップしてください。');
      return;
    }

    setSending(true);
    setFeedback(null);
    try {
      const results = await window.linkflow.sendFiles(paths);
      const okCount = results.filter((r) => r.status === 'success').length;
      const errCount = results.length - okCount;
      setFeedback(
        errCount === 0
          ? `${okCount} 件のファイルを送信しました`
          : `${okCount} 件成功 / ${errCount} 件失敗しました`
      );
    } catch (e) {
      setFeedback(e instanceof Error ? e.message : '送信中にエラーが発生しました');
    } finally {
      setSending(false);
    }
  };

  const handleDrop = (e: React.DragEvent<HTMLDivElement>) => {
    e.preventDefault();
    setDragging(false);
    if (e.dataTransfer.files && e.dataTransfer.files.length > 0) {
      void sendFileObjects(e.dataTransfer.files);
    }
  };

  const handleSendUrl = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!urlInput.trim()) return;
    setSending(true);
    setFeedback(null);
    try {
      const rec = await window.linkflow.sendUrl(urlInput);
      if (rec.status === 'success') {
        setFeedback(`URL をスマホで開きました: ${rec.url}`);
        setUrlInput('');
      } else {
        setFeedback(rec.detail ?? 'URL 送信に失敗しました');
      }
    } finally {
      setSending(false);
    }
  };

  return (
    <div>
      <div className="card">
        <h2 className="card-title">ファイル・写真・APK 送信</h2>
        <div
          className={`drop-zone ${dragging ? 'dragging' : ''}`}
          onDragOver={(e) => {
            e.preventDefault();
            setDragging(true);
          }}
          onDragLeave={() => setDragging(false)}
          onDrop={handleDrop}
        >
          <div style={{ fontSize: 15, fontWeight: 700, marginBottom: 6 }}>
            ここにファイル・写真・.apk をドロップ
          </div>
          <div className="muted" style={{ marginBottom: 14 }}>
            {state.settings.adbSilentInstall
              ? '.apk は ADB 接続中なら自動サイレント導入、未接続ならワイヤレス転送されます'
              : '.apk を含むすべてのファイルをワイヤレスでスマホへ送信します'}
          </div>
          <input
            ref={fileInputRef}
            type="file"
            multiple
            style={{ display: 'none' }}
            onChange={(e) => {
              if (e.target.files) {
                void sendFileObjects(e.target.files);
                e.target.value = '';
              }
            }}
          />
          <button
            className="btn btn-primary"
            disabled={sending || !state.pairedDevice}
            onClick={() => fileInputRef.current?.click()}
          >
            {sending ? '送信中...' : 'ファイルを選択して送信'}
          </button>
        </div>

        <form onSubmit={(e) => void handleSendUrl(e)} style={{ marginTop: 16 }}>
          <div className="muted" style={{ marginBottom: 6 }}>
            URL ワンタップ引き継ぎ（http:// または https://）
          </div>
          <div className="row">
            <input
              className="input"
              type="url"
              placeholder="https://example.com"
              value={urlInput}
              onChange={(e) => setUrlInput(e.target.value)}
            />
            <button
              className="btn btn-primary"
              type="submit"
              disabled={sending || !state.pairedDevice || !urlInput.trim()}
            >
              スマホで開く
            </button>
          </div>
        </form>

        {feedback && (
          <div className="pill" style={{ marginTop: 12, borderRadius: 8 }}>
            {feedback}
          </div>
        )}
      </div>

      <div className="card">
        <div className="row" style={{ justifyContent: 'space-between', marginBottom: 8 }}>
          <h2 className="card-title" style={{ margin: 0 }}>Xperia で書類スキャン</h2>
          {state.pendingScanRequestId && (
            <span className="pill" style={{ borderColor: 'var(--warn)', color: '#fcd34d' }}>
              <span className="pill-dot warn" />
              スマホで撮影・送信待機中...
            </span>
          )}
        </div>
        <div className="muted" style={{ marginBottom: 12 }}>
          Xperia のカメラを起動し、撮影した書類 PDF や画像をそのまま PC へ自動保存します
        </div>
        <div className="row" style={{ flexWrap: 'wrap' }}>
          <button
            className="btn btn-primary"
            disabled={scanRequesting || !state.pairedDevice}
            onClick={() => void handleRequestScan('document_pdf')}
          >
            書類PDFスキャン
          </button>
          <button
            className="btn"
            disabled={scanRequesting || !state.pairedDevice}
            onClick={() => void handleRequestScan('document_bw')}
          >
            白黒くっきり
          </button>
          <button
            className="btn"
            disabled={scanRequesting || !state.pairedDevice}
            onClick={() => void handleRequestScan('photo')}
          >
            そのまま撮影
          </button>
        </div>

        {scanFeedback && (
          <div className="pill" style={{ marginTop: 12, borderRadius: 8 }}>
            {scanFeedback}
          </div>
        )}

        {state.latestScanResult && (
          <div className="history-item" style={{ marginTop: 12 }}>
            <div style={{ minWidth: 0, flex: 1 }}>
              <div style={{ fontWeight: 600 }}>
                最新スキャン受信: {state.latestScanResult.fileName}
              </div>
              <div className="mono muted" style={{ marginTop: 4 }}>
                {state.latestScanResult.savedPath}（
                {new Date(state.latestScanResult.receivedAt).toLocaleTimeString('ja-JP')}）
              </div>
            </div>
            <button
              className="btn"
              onClick={() => void window.linkflow.openSavedPath(state.latestScanResult!.savedPath)}
            >
              保存先を開く
            </button>
          </div>
        )}
      </div>

      <div className="card">
        <h2 className="card-title">送受信履歴</h2>
        {state.history.length === 0 ? (
          <div className="muted">まだ送受信の履歴はありません。</div>
        ) : (
          <div className="history-list">
            {state.history.map((item) => (
              <div key={item.id} className="history-item">
                <div style={{ minWidth: 0, flex: 1 }}>
                  <div className="row" style={{ gap: 8 }}>
                    <span className="pill" style={{ padding: '2px 8px' }}>
                      {item.direction === 'send' ? '送信' : '受信'} / {item.kind}
                    </span>
                    <strong
                      style={{
                        overflow: 'hidden',
                        textOverflow: 'ellipsis',
                        whiteSpace: 'nowrap'
                      }}
                    >
                      {item.name}
                    </strong>
                  </div>
                  <div className="muted" style={{ marginTop: 4 }}>
                    {new Date(item.timestamp).toLocaleTimeString('ja-JP')}
                    {item.detail ? ` — ${item.detail}` : ''}
                  </div>
                </div>
                <div className="row">
                  <span
                    className="pill"
                    style={{
                      borderColor: item.status === 'success' ? 'var(--ok)' : 'var(--err)',
                      color: item.status === 'success' ? '#86efac' : '#fca5a5'
                    }}
                  >
                    {item.status === 'success' ? '完了' : '失敗'}
                  </span>
                  {item.savedPath && item.direction === 'receive' && (
                    <button
                      className="btn"
                      onClick={() => void window.linkflow.openSavedPath(item.savedPath!)}
                    >
                      フォルダ
                    </button>
                  )}
                </div>
              </div>
            ))}
          </div>
        )}
      </div>
    </div>
  );
};
