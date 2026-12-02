import React, { useEffect, useRef, useState } from 'react';
import type { SeamlessCursorSide } from '../electron/protocol';

interface SeamlessCursorOverlayProps {
  side: SeamlessCursorSide;
}

export const SeamlessCursorOverlay: React.FC<SeamlessCursorOverlayProps> = ({ side }) => {
  const rootRef = useRef<HTMLDivElement | null>(null);
  const lastPointRef = useRef<{ x: number; y: number } | null>(null);
  const lockFailedRef = useRef(false);
  const [pointerLocked, setPointerLocked] = useState(false);

  useEffect(() => {
    rootRef.current?.focus();

    const onPointerLockChange = () => {
      const locked = document.pointerLockElement === rootRef.current;
      setPointerLocked(locked);
      if (locked) {
        lockFailedRef.current = false;
      }
    };

    const onPointerLockError = () => {
      lockFailedRef.current = true;
    };

    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        e.preventDefault();
        if (document.pointerLockElement) {
          document.exitPointerLock?.();
        }
        void window.linkflow.exitSeamlessCursor();
        return;
      }

      if (e.key === 'Enter') {
        e.preventDefault();
        window.linkflow.sendSeamlessCursorEvent({ action: 'key', key: 'enter' });
        return;
      }

      if (e.key === 'Backspace') {
        e.preventDefault();
        window.linkflow.sendSeamlessCursorEvent({ action: 'key', key: 'backspace' });
        return;
      }

      if (e.key === 'BrowserBack') {
        e.preventDefault();
        window.linkflow.sendSeamlessCursorEvent({ action: 'key', key: 'back' });
        return;
      }

      if (!e.ctrlKey && !e.metaKey && !e.altKey && e.key.length === 1) {
        e.preventDefault();
        window.linkflow.sendSeamlessCursorEvent({ action: 'text_input', text: e.key });
      }
    };

    document.addEventListener('pointerlockchange', onPointerLockChange);
    document.addEventListener('pointerlockerror', onPointerLockError);
    window.addEventListener('keydown', onKeyDown);
    return () => {
      document.removeEventListener('pointerlockchange', onPointerLockChange);
      document.removeEventListener('pointerlockerror', onPointerLockError);
      window.removeEventListener('keydown', onKeyDown);
      if (document.pointerLockElement) {
        document.exitPointerLock?.();
      }
    };
  }, []);

  const handleMouseMove = (e: React.MouseEvent<HTMLDivElement>) => {
    if (document.pointerLockElement === rootRef.current) {
      if (e.movementX !== 0 || e.movementY !== 0) {
        window.linkflow.sendSeamlessCursorEvent({
          action: 'move',
          dx: e.movementX,
          dy: e.movementY
        });
      }
      return;
    }

    const prev = lastPointRef.current;
    lastPointRef.current = { x: e.clientX, y: e.clientY };
    if (prev) {
      const dx = e.clientX - prev.x;
      const dy = e.clientY - prev.y;
      if (dx !== 0 || dy !== 0) {
        window.linkflow.sendSeamlessCursorEvent({ action: 'move', dx, dy });
      }
    }
  };

  const handleMouseDown = (e: React.MouseEvent<HTMLDivElement>) => {
    if ((e.target as HTMLElement).closest('button')) return;
    const isLocked = document.pointerLockElement === rootRef.current;
    if (!isLocked && !lockFailedRef.current) {
      try {
        rootRef.current?.requestPointerLock?.();
        if (e.button === 0) {
          return;
        }
      } catch {
        lockFailedRef.current = true;
      }
    }
    const button = e.button === 2 ? 'right' : 'left';
    window.linkflow.sendSeamlessCursorEvent({ action: 'click', button });
  };

  const handleWheel = (e: React.WheelEvent<HTMLDivElement>) => {
    const dy = Math.round(e.deltaY);
    if (dy !== 0) {
      window.linkflow.sendSeamlessCursorEvent({ action: 'scroll', dy });
    }
  };

  return (
    <div
      ref={rootRef}
      tabIndex={0}
      onMouseMove={handleMouseMove}
      onMouseDown={handleMouseDown}
      onContextMenu={(e) => e.preventDefault()}
      onWheel={handleWheel}
      style={{
        width: '100vw',
        height: '100vh',
        background: 'rgba(15, 23, 42, 0.22)',
        display: 'flex',
        flexDirection: 'column',
        alignItems: 'center',
        paddingTop: 18,
        cursor: pointerLocked ? 'none' : 'crosshair',
        outline: 'none'
      }}
    >
      <div
        className="card"
        style={{
          padding: '10px 16px',
          display: 'flex',
          alignItems: 'center',
          gap: 10,
          background: 'rgba(15, 23, 42, 0.92)'
        }}
      >
        <span className="pill">
          <span className="pill-dot ok" />
          シームレスカーソル稼働中（{side === 'left' ? '左端' : '右端'}）
        </span>
        <span className="muted">
          {pointerLocked
            ? 'マウス・キーボード入力を Xperia へ送信中（Esc で PC へ戻る）'
            : '画面をクリックでカーソル捕捉 / Esc で PC へ戻る'}
        </span>
        <button
          className="btn"
          onClick={() => window.linkflow.sendSeamlessCursorEvent({ action: 'key', key: 'back' })}
        >
          戻る
        </button>
        <button
          className="btn"
          onClick={() => window.linkflow.sendSeamlessCursorEvent({ action: 'key', key: 'home' })}
        >
          ホーム
        </button>
        <button
          className="btn"
          onClick={() => window.linkflow.sendSeamlessCursorEvent({ action: 'key', key: 'recents' })}
        >
          履歴
        </button>
        <button
          className="btn btn-primary"
          onClick={() => void window.linkflow.exitSeamlessCursor()}
        >
          PC に戻る (Esc)
        </button>
      </div>
    </div>
  );
};
