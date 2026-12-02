import React, { useEffect, useRef, useState } from 'react';
import type { PhotoItem } from '../electron/protocol';
import type { LinkFlowStateSnapshot, PhotoTrayItem } from '../electron/types';
import { Icon } from './ui/Icon';
import { useToast } from './ui/Toast';

interface PhotoTrayProps {
  state: LinkFlowStateSnapshot;
  /** ヘッダーの再読み込みボタンが押されるたびに増える合図 */
  reloadSignal: number;
}

export const PhotoTray: React.FC<PhotoTrayProps> = ({ state, reloadSignal }) => {
  const { say } = useToast();
  const [photos, setPhotos] = useState<PhotoTrayItem[]>([]);
  const [isMetered, setIsMetered] = useState(state.connection.isMetered);
  const [loading, setLoading] = useState(false);
  const lastSignalRef = useRef(reloadSignal);

  const syncMode = state.settings.meteredSyncMode;
  const effectiveMetered = state.connection.isMetered || isMetered;
  const isManualBlocked = effectiveMetered && syncMode === 'manual_only';

  const loadPhotos = async () => {
    if (!state.pairedDevice) return;
    setLoading(true);
    try {
      const res = await window.linkflow.fetchRecentPhotos(24);
      setPhotos(res.items);
      setIsMetered(res.isMetered);
    } catch (e) {
      say(e instanceof Error ? e.message : '写真の取得に失敗しました');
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

  // ヘッダーの再読み込みボタン（手動のみモードでも押せば読み込む）
  useEffect(() => {
    if (reloadSignal === lastSignalRef.current) return;
    lastSignalRef.current = reloadSignal;
    void loadPhotos();
  }, [reloadSignal]);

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
    say(`「${photo.name}」の原本を取得しています...`);
    try {
      const res = await window.linkflow.fetchPhotoFullAndCopy(photo);
      say(
        res.copied
          ? `「${photo.name}」を取得しクリップボードへコピーしました`
          : `「${photo.name}」を保存しました (${res.savedPath})`
      );
    } catch (e) {
      say(e instanceof Error ? e.message : '原本の取得に失敗しました');
    }
  };

  const handleDragStart = (e: React.DragEvent, photo: PhotoItem) => {
    e.preventDefault();
    void window.linkflow.startPhotoDrag(photo);
  };

  if (!state.pairedDevice) {
    return (
      <div className="banner info">
        Android 端末とペアリングすると、スマホの最新写真サムネイルが表示されます。
      </div>
    );
  }

  return (
    <div className="stack" style={{ gap: 12 }}>
      {effectiveMetered && syncMode === 'thumbnail_only' && (
        <div className="banner warn">
          <Icon name="metered" />
          従量回線のため、サムネイルだけ読み込んでいます。元の画像はクリックしたときに取得します。
        </div>
      )}
      {effectiveMetered && syncMode === 'full_sync' && (
        <div className="banner info">
          <Icon name="metered" />
          従量回線ですが、設定により通常どおり自動で同期しています。
        </div>
      )}
      {isManualBlocked && (
        <div className="banner warn">
          <Icon name="metered" />
          <span style={{ flex: 1 }}>
            従量回線のため自動同期を止めています。必要なときだけ「手動で読み込む」を押してください。
          </span>
          <button
            type="button"
            className="btn sm"
            disabled={loading}
            onClick={() => void loadPhotos()}
          >
            {loading ? '読み込み中...' : '手動で読み込む'}
          </button>
        </div>
      )}

      {photos.length === 0 ? (
        <div className="list-empty">
          {loading
            ? '写真一覧を取得中...'
            : isManualBlocked
              ? '自動同期は止まっています。「手動で読み込む」で取得できます。'
              : '表示できる写真がありません。右上の再読み込みをお試しください。'}
        </div>
      ) : (
        <div className="photo-grid">
          {photos.map((photo) => (
            <button
              key={photo.id}
              type="button"
              className="photo"
              draggable
              onClick={() => void handleClickPhoto(photo)}
              onDragStart={(e) => handleDragStart(e, photo)}
              aria-label={`${photo.name} をクリップボードにコピー（ドラッグで PC へ保存）`}
              title={`${photo.name} (${Math.round(photo.size / 1024)} KB)・クリックでコピー、ドラッグで保存`}
            >
              {photo.thumbDataUrl ? (
                <img src={photo.thumbDataUrl} alt="" draggable={false} />
              ) : (
                <span>サムネイルなし</span>
              )}
              <span className="photo-ov">
                <Icon name="copy" size={22} />
              </span>
            </button>
          ))}
        </div>
      )}
    </div>
  );
};
