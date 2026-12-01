import React, { useRef, useState } from 'react';

export const EdgeDropApp: React.FC = () => {
  const [expanded, setExpanded] = useState(false);
  const [dragging, setDragging] = useState(false);
  const [sending, setSending] = useState(false);
  const [message, setMessage] = useState<string>('ここにドロップしてスマホへ送信');
  const collapseTimerRef = useRef<number | null>(null);

  const cancelCollapse = () => {
    if (collapseTimerRef.current !== null) {
      window.clearTimeout(collapseTimerRef.current);
      collapseTimerRef.current = null;
    }
  };

  const expand = () => {
    cancelCollapse();
    if (!expanded) {
      setExpanded(true);
      void window.linkflow.edgeDropSetExpanded(true);
    }
  };

  const scheduleCollapse = (delayMs = 180) => {
    cancelCollapse();
    if (sending) return;
    collapseTimerRef.current = window.setTimeout(() => {
      setDragging(false);
      setExpanded(false);
      void window.linkflow.edgeDropSetExpanded(false);
    }, delayMs);
  };

  const handleDrop = async (e: React.DragEvent<HTMLDivElement>) => {
    e.preventDefault();
    cancelCollapse();
    setDragging(false);

    const files = Array.from(e.dataTransfer.files);
    const paths = window.linkflow.getDropFilePaths(files);
    if (paths.length === 0) {
      setMessage('ファイルを認識できませんでした');
      scheduleCollapse(1200);
      return;
    }

    setSending(true);
    setMessage(`${paths.length} 件を送信中...`);
    try {
      const results = await window.linkflow.sendFiles(paths);
      const ok = results.filter((r) => r.status === 'success').length;
      setMessage(`${ok} / ${results.length} 件を送信しました`);
    } catch (err) {
      setMessage(err instanceof Error ? err.message : '送信に失敗しました');
    } finally {
      setSending(false);
      setTimeout(() => {
        setMessage('ここにドロップしてスマホへ送信');
        scheduleCollapse(200);
      }, 1500);
    }
  };

  return (
    <div
      className="edge-root"
      onMouseEnter={expand}
      onMouseLeave={() => scheduleCollapse(180)}
      onDragEnter={(e) => {
        e.preventDefault();
        expand();
        setDragging(true);
      }}
      onDragOver={(e) => {
        e.preventDefault();
        cancelCollapse();
        setDragging(true);
      }}
      onDrop={(e) => void handleDrop(e)}
    >
      {!expanded ? (
        <div className="edge-handle" title="LinkFlow クイックドロップ" />
      ) : (
        <div className={`edge-panel ${dragging ? 'dragging' : ''}`}>
          <div style={{ fontWeight: 700, fontSize: 15, color: '#93c5fd' }}>LinkFlow</div>
          <div>
            <div style={{ fontSize: 14, fontWeight: 700, marginBottom: 8 }}>{message}</div>
            <div className="muted">写真・ファイル・.apk に対応</div>
          </div>
          <div className="muted" style={{ fontSize: 11 }}>
            マウスを外すと自動で格納されます
          </div>
        </div>
      )}
    </div>
  );
};
