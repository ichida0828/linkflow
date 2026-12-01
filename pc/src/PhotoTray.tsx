import React, { useEffect, useState } from 'react';
import type { PhotoItem } from '../electron/protocol';
import type { LinkFlowStateSnapshot, PhotoTrayItem } from '../electron/types';

interface PhotoTrayProps {
  state: LinkFlowStateSnapshot;
}

export const PhotoTray: React.FC<PhotoTrayProps> = ({ state }) => {
  const [photos, setPhotos] = useState<PhotoTrayItem[]>([]);
  const [isMetered, setIsMetered] = useState(state.connection.isMetered);
  const [loading, setLoading] = useState(false);
  const [statusMessage, setStatusMessage] = useState<string | null>(null);

  const syncMode = state.settings.meteredSyncMode;
  const effectiveMetered = state.connection.isMetered || isMetered;
  const isManualBlocked = effectiveMetered && syncMode === 'manual_only';

  const loadPhotos = async () => {
    if (!state.pairedDevice) return;
    setLoading(true);
    setStatusMessage(null);
    try {
      const res = await window.linkflow.fetchRecentPhotos(24);
      setPhotos(res.items);
      setIsMetered(res.isMetered);
    } catch (e) {
      setStatusMessage(e instanceof Error ? e.message : '写真の取得に失敗しました');
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => {
    setIsMetered(state.connection.isMetered);
  }, [state.connection.isMetered]);

  useEffect(() => {
    if (state.pairedDevice && state.connection.androidReachable && !isManualBlocked) {
      void loadPhotos();
    }
  }, [state.pairedDevice?.deviceId, state.connection.androidReachable, isManualBlocked, syncMode]);

  useEffect(() => {
    const unsubscribe = window.linkflow.onPhotoAdded((addedItem) => {
      if (isManualBlocked) return;
      void loadPhotos();
      if (effectiveMetered && syncMode === 'full_sync') {
        void window.linkflow.fetchPhotoFullAndCopy(addedItem).catch(() => {
          // 自動原本取得失敗時は一覧表示のみ継続
        });
      }
    });
    return unsubscribe;
  }, [state.pairedDevice?.deviceId, isManualBlocked, effectiveMetered, syncMode]);

  const handleClickPhoto = async (photo: PhotoItem) => {
    setStatusMessage(`「${photo.name}」の原本を取得しています...`);
    try {
      const res = await window.linkflow.fetchPhotoFullAndCopy(photo);
      setStatusMessage(
        res.copied
          ? `「${photo.name}」を取得しクリップボードへコピーしました`
          : `「${photo.name}」を保存しました (${res.savedPath})`
      );
    } catch (e) {
      setStatusMessage(e instanceof Error ? e.message : '原本の取得に失敗しました');
    }
  };

  const handleDragStart = (e: React.DragEvent, photo: PhotoItem) => {
    e.preventDefault();
    void window.linkflow.startPhotoDrag(photo);
  };

  if (!state.pairedDevice) {
    return (
      <div className="card">
        <h2 className="card-title">最新写真トレイ</h2>
        <p className="muted">Android 端末とペアリングすると、スマホの最新写真サムネイルが表示されます。</p>
      </div>
    );
  }

  return (
    <div className="card">
      <div className="row" style={{ justifyContent: 'space-between', marginBottom: 12, flexWrap: 'wrap' }}>
        <div className="row" style={{ flexWrap: 'wrap' }}>
          <h2 className="card-title" style={{ margin: 0 }}>最新写真トレイ</h2>
          {effectiveMetered && syncMode === 'thumbnail_only' && (
            <span className="pill" style={{ borderColor: 'var(--warn)', color: '#fcd34d' }}>
              <span className="pill-dot warn" />
              5G 省データ表示中（サムネイルのみ自動同期・クリックで原本取得）
            </span>
          )}
          {effectiveMetered && syncMode === 'full_sync' && (
            <span className="pill" style={{ borderColor: 'var(--accent)', color: '#93c5fd' }}>
              <span className="pill-dot ok" />
              5G 通常同期モード（従量回線でも自動同期）
            </span>
          )}
          {isManualBlocked && (
            <span className="pill" style={{ borderColor: 'var(--err)', color: '#fca5a5' }}>
              <span className="pill-dot err" />
              5G 自動同期オフ（手動のみ）
            </span>
          )}
        </div>
        <button className="btn" onClick={() => void loadPhotos()} disabled={loading}>
          {loading ? '読み込み中...' : isManualBlocked ? '手動で読み込む' : '再読み込み'}
        </button>
      </div>

      {isManualBlocked && (
        <div
          className="card"
          style={{
            background: 'rgba(239, 68, 68, 0.1)',
            borderColor: 'rgba(239, 68, 68, 0.4)',
            padding: '10px 14px',
            marginBottom: 12
          }}
        >
          <div style={{ fontSize: 13 }}>
            モバイル回線（5G / 従量課金）接続中のため自動同期を停止しています。必要なときだけ「手動で読み込む」を押してください。
          </div>
        </div>
      )}

      <p className="muted" style={{ marginTop: 0, marginBottom: 12 }}>
        写真をクリックすると原本を取得してクリップボードへコピーします。他アプリへそのままドラッグもできます。
      </p>

      {statusMessage && (
        <div className="pill" style={{ marginBottom: 12, borderRadius: 8 }}>
          {statusMessage}
        </div>
      )}

      {photos.length === 0 ? (
        <div className="muted" style={{ padding: '24px 0', textAlign: 'center' }}>
          {loading
            ? '写真一覧を取得中...'
            : isManualBlocked
              ? '自動同期は停止中です。手動読み込みボタンで取得できます。'
              : '表示できる写真がありません。「再読み込み」をお試しください。'}
        </div>
      ) : (
        <div className="photo-grid">
          {photos.map((photo) => (
            <div
              key={photo.id}
              className="photo-card"
              draggable
              onClick={() => void handleClickPhoto(photo)}
              onDragStart={(e) => handleDragStart(e, photo)}
              title={`${photo.name} (${Math.round(photo.size / 1024)} KB)`}
            >
              {photo.thumbDataUrl ? (
                <img className="photo-thumb" src={photo.thumbDataUrl} alt={photo.name} />
              ) : (
                <div className="photo-thumb">サムネイルなし</div>
              )}
              <div className="photo-meta">{photo.name}</div>
            </div>
          ))}
        </div>
      )}
    </div>
  );
};
