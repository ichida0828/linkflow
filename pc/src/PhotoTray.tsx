import React, { memo, useCallback, useEffect, useRef, useState } from 'react';
import { mergeAddedPhoto } from '../electron/photoThumbCache';
import type { PhotoItem } from '../electron/protocol';
import type { LinkFlowStateSnapshot, PhotoTrayItem } from '../electron/types';
import { Icon } from './ui/Icon';
import { useToast } from './ui/Toast';

interface PhotoTileProps {
  photo: PhotoTrayItem;
  isSaving: boolean;
  isSaved: boolean;
  onSelect: (photo: PhotoItem) => void;
  onDrag: (e: React.DragEvent, photo: PhotoItem) => void;
}

const PhotoTile = memo<PhotoTileProps>(({ photo, isSaving, isSaved, onSelect, onDrag }) => (
  <button
    type="button"
    className={`photo${isSaving ? ' saving' : isSaved ? ' saved' : ''}`}
    disabled={isSaving}
    draggable={!isSaving}
    aria-busy={isSaving}
    onClick={() => onSelect(photo)}
    onDragStart={(e) => onDrag(e, photo)}
    aria-label={
      isSaving
        ? `${photo.name} を保存中です`
        : `${photo.name} をクリップボードにコピー（ドラッグで PC へ保存）`
    }
    title={
      isSaving
        ? `${photo.name} を保存中...`
        : `${photo.name} (${Math.round(photo.size / 1024)} KB)・クリックでコピー、ドラッグで保存`
    }
  >
    {photo.thumbDataUrl ? (
      <img src={photo.thumbDataUrl} alt="" draggable={false} decoding="async" />
    ) : (
      <span>サムネイルなし</span>
    )}
    <span className="photo-ov">
      {isSaving ? (
        <>
          <span className="photo-spinner" aria-hidden="true" />
          <span className="photo-ov-label">保存中...</span>
        </>
      ) : isSaved ? (
        <>
          <Icon name="check" size={22} />
          <span className="photo-ov-label">保存済み</span>
        </>
      ) : (
        <Icon name="copy" size={22} />
      )}
    </span>
  </button>
));

/** 帯（1 行）に出す枚数。畳んでいるときはこの枚数だけ並べる */
export const PHOTO_STRIP_COUNT = 7;

interface PhotoTrayProps {
  state: LinkFlowStateSnapshot;
  /** 再読み込みボタンが押されるたびに増える合図 */
  reloadSignal: number;
  /** true なら取得した写真をすべて並べ、false なら 1 行（7 枚）だけ */
  expanded: boolean;
}

export const PhotoTray: React.FC<PhotoTrayProps> = ({ state, reloadSignal, expanded }) => {
  const { say } = useToast();
  const [photos, setPhotos] = useState<PhotoTrayItem[]>([]);
  const [isMetered, setIsMetered] = useState(state.connection.isMetered);
  const [loading, setLoading] = useState(false);
  const [savingIds, setSavingIds] = useState<Set<string>>(() => new Set());
  const [savedIds, setSavedIds] = useState<Set<string>>(() => new Set());
  const savingIdsRef = useRef<Set<string>>(new Set());
  const savedTimersRef = useRef<Map<string, number>>(new Map());
  const lastSignalRef = useRef(reloadSignal);
  const hasLoadedRef = useRef(false);

  useEffect(() => {
    return () => {
      for (const timerId of savedTimersRef.current.values()) {
        window.clearTimeout(timerId);
      }
      savedTimersRef.current.clear();
    };
  }, []);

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
      hasLoadedRef.current = true;
    } catch (e) {
      say(e instanceof Error ? e.message : '写真の取得に失敗しました', 'err');
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => {
    hasLoadedRef.current = false;
  }, [state.pairedDevice?.deviceId]);

  useEffect(() => {
    setIsMetered(state.connection.isMetered);
  }, [state.connection.isMetered]);

  useEffect(() => {
    if (state.pairedDevice && state.connection.androidReachable && !isManualBlocked) {
      void loadPhotos();
    }
  }, [state.pairedDevice?.deviceId, state.connection.androidReachable, isManualBlocked, syncMode]);

  // 再読み込みボタン（手動のみモードでも押せば読み込む）
  useEffect(() => {
    if (reloadSignal === lastSignalRef.current) return;
    lastSignalRef.current = reloadSignal;
    void loadPhotos();
  }, [reloadSignal]);

  useEffect(() => {
    let cancelled = false;
    const unsubscribe = window.linkflow.onPhotoAdded((addedItem) => {
      if (isManualBlocked) return;
      if (!hasLoadedRef.current) {
        void loadPhotos();
      } else {
        void window.linkflow
          .fetchPhotoThumb(addedItem)
          .then((withThumb) => {
            if (cancelled) return;
            setPhotos((prev) => mergeAddedPhoto(prev, withThumb, 24));
          })
          .catch(() => {
            if (!cancelled) {
              void loadPhotos();
            }
          });
      }
      if (effectiveMetered && syncMode === 'full_sync') {
        void window.linkflow.fetchPhotoFullAndCopy(addedItem).catch(() => {
          // 自動原本取得失敗時は一覧表示のみ継続
        });
      }
    });
    return () => {
      cancelled = true;
      unsubscribe();
    };
  }, [state.pairedDevice?.deviceId, isManualBlocked, effectiveMetered, syncMode]);

  const handleClickPhoto = useCallback(async (photo: PhotoItem) => {
    if (savingIdsRef.current.has(photo.id)) return;
    savingIdsRef.current.add(photo.id);
    setSavingIds((prev) => new Set(prev).add(photo.id));
    say(`「${photo.name}」の原本を保存しています...`, 'info');
    try {
      const res = await window.linkflow.fetchPhotoFullAndCopy(photo);
      const prevTimer = savedTimersRef.current.get(photo.id);
      if (prevTimer !== undefined) {
        window.clearTimeout(prevTimer);
      }
      setSavedIds((prev) => new Set(prev).add(photo.id));
      const timerId = window.setTimeout(() => {
        savedTimersRef.current.delete(photo.id);
        setSavedIds((prev) => {
          if (!prev.has(photo.id)) return prev;
          const next = new Set(prev);
          next.delete(photo.id);
          return next;
        });
      }, 1400);
      savedTimersRef.current.set(photo.id, timerId);
      say(
        res.copied
          ? `「${photo.name}」を保存しクリップボードへコピーしました`
          : `「${photo.name}」を保存しました (${res.savedPath})`
      );
    } catch (e) {
      say(e instanceof Error ? e.message : '原本の保存に失敗しました', 'err');
    } finally {
      savingIdsRef.current.delete(photo.id);
      setSavingIds((prev) => {
        if (!prev.has(photo.id)) return prev;
        const next = new Set(prev);
        next.delete(photo.id);
        return next;
      });
    }
  }, [say]);

  const handleDragStart = useCallback((e: React.DragEvent, photo: PhotoItem) => {
    e.preventDefault();
    if (savingIdsRef.current.has(photo.id)) return;
    void window.linkflow.startPhotoDrag(photo);
  }, []);

  if (!state.pairedDevice) {
    return (
      <div className="banner info">
        スマホとつなぐと、スマホの最近の写真がここに並びます。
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
              : '表示できる写真がありません。再読み込みをお試しください。'}
        </div>
      ) : (
        <div className="photo-grid">
          {(expanded ? photos : photos.slice(0, PHOTO_STRIP_COUNT)).map((photo) => {
            const isSaving = savingIds.has(photo.id);
            const isSaved = !isSaving && savedIds.has(photo.id);
            return (
              <PhotoTile
                key={photo.id}
                photo={photo}
                isSaving={isSaving}
                isSaved={isSaved}
                onSelect={handleClickPhoto}
                onDrag={handleDragStart}
              />
            );
          })}
        </div>
      )}
    </div>
  );
};
