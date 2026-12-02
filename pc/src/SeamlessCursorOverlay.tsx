import React from 'react';
import type { SeamlessCursorSide } from '../electron/protocol';

interface SeamlessCursorOverlayProps {
  side: SeamlessCursorSide;
}

/**
 * Win32 フックによる Xperia 操作中、中央アンカー位置で Windows カーソルを見えなくするための軽量透過シールド。
 * OS カーソル自体を変更しないため、異常終了時にも PC カーソルは消えない。
 */
export const SeamlessCursorOverlay: React.FC<SeamlessCursorOverlayProps> = ({ side: _side }) => {
  return (
    <div
      style={{
        width: '100vw',
        height: '100vh',
        background: 'rgba(0, 0, 0, 0.01)',
        cursor: 'none',
        userSelect: 'none',
        pointerEvents: 'none'
      }}
    />
  );
};
