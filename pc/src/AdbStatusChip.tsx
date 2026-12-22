import React, { useEffect } from 'react';
import type { ScrcpyStatus } from '../electron/types';
import { Pill } from './ui/parts';

interface AdbStatusChipProps {
  status: ScrcpyStatus;
  open: boolean;
  refreshing: boolean;
  onToggle: () => void;
  onRefresh: () => void;
  onOpenAdbSettings: () => void;
}

/** ヘッダー右上の ADB 接続状況チップと詳細ポップオーバー */
export const AdbStatusChip: React.FC<AdbStatusChipProps> = ({
  status,
  open,
  refreshing,
  onToggle,
  onRefresh,
  onOpenAdbSettings
}) => {
  const adbCount = status.adbDevices.length;
  let color: string;
  let soft: string;
  let chipLabel: string;
  let headline: string;
  let stateDesc: string;

  if (adbCount > 0) {
    color = 'var(--ok)';
    soft = 'var(--ok-soft)';
    chipLabel = 'ADB 接続中';
    headline = 'ADB 接続中';
    stateDesc = `${adbCount} 台接続中`;
  } else if (status.adbAvailable) {
    color = 'var(--r-none)';
    soft = 'var(--r-none-soft)';
    chipLabel = 'ADB 未接続';
    headline = 'ADB 未接続';
    stateDesc = '接続中の端末はありません';
  } else {
    color = 'var(--err-text)';
    soft = 'var(--err-soft)';
    chipLabel = 'ADB なし';
    headline = 'ADB 利用不可';
    stateDesc = 'adb コマンドが見つかりません';
  }

  useEffect(() => {
    if (!open) return;
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onToggle();
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [open, onToggle]);

  return (
    <>
      <button
        type="button"
        className="chip"
        onClick={onToggle}
        aria-expanded={open}
        aria-haspopup="dialog"
        aria-label={`${chipLabel}（押すと ADB の詳細）`}
        title={chipLabel}
      >
        <span className="chip-dot" style={{ background: color }} />
        <span>{chipLabel}</span>
      </button>

      {open && (
        <>
          <button
            type="button"
            className="popover-backdrop"
            onClick={onToggle}
            aria-label="ADB 接続の詳細を閉じる"
            tabIndex={-1}
          />
          <div className="popover" role="dialog" aria-label="ADB 接続の詳細">
            <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
              <span className="status-dot" style={{ background: color, boxShadow: `0 0 0 5px ${soft}` }} />
              <span style={{ fontWeight: 700, fontSize: 16 }}>{headline}</span>
              <Pill tone="warn" small>
                β版
              </Pill>
            </div>
            <div className="kv">
              <span>状態</span>
              <span>{stateDesc}</span>
              {adbCount > 0 && (
                <>
                  <span>端末</span>
                  <span className="mono">{status.adbDevices.join(', ')}</span>
                </>
              )}
              <span>scrcpy</span>
              <span>{status.installed ? '導入済み' : '未検出'}</span>
            </div>
            <div className="text-13 muted">
              ※ β版機能は同一 Wi-Fi / テザリング / USB 接続時のみ利用できます。
            </div>
            <div style={{ display: 'grid', gridTemplateColumns: 'repeat(2, minmax(0, 1fr))', gap: 8 }}>
              <button type="button" className="btn pri" disabled={refreshing} onClick={onRefresh}>
                {refreshing ? '確認中...' : '状態を再確認'}
              </button>
              <button type="button" className="btn" onClick={onOpenAdbSettings}>
                ADB の設定
              </button>
            </div>
          </div>
        </>
      )}
    </>
  );
};
