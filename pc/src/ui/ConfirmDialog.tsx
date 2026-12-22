import React, { useId, useLayoutEffect, useRef } from 'react';

/**
 * 取り消せない操作の前に出す確認。表示したいときだけ描画する。
 * 標準の dialog 要素を使うので、後ろの画面は操作できず、Esc で閉じられる。
 */
export const ConfirmDialog: React.FC<{
  title: string;
  body: string;
  confirmLabel: string;
  onConfirm: () => void;
  onCancel: () => void;
}> = ({ title, body, confirmLabel, onConfirm, onCancel }) => {
  const ref = useRef<HTMLDialogElement>(null);
  const id = useId();

  // 画面から外れる前に close() を呼ぶと、開く前に選ばれていたボタンへフォーカスが戻る
  useLayoutEffect(() => {
    const dialog = ref.current;
    dialog?.showModal();
    return () => dialog?.close();
  }, []);

  return (
    <dialog
      ref={ref}
      className="confirm"
      aria-labelledby={`${id}-title`}
      aria-describedby={`${id}-body`}
      onCancel={(e) => {
        e.preventDefault();
        onCancel();
      }}
      onClick={(e) => {
        // 中身ではなく、外側の暗い部分を押したとき
        if (e.target === e.currentTarget) onCancel();
      }}
    >
      <div className="confirm-inner">
        <h2 id={`${id}-title`} className="confirm-title">
          {title}
        </h2>
        <p id={`${id}-body`} className="confirm-body">
          {body}
        </p>
        <div className="confirm-actions">
          {/* 先頭に置くことで、開いた直後は「キャンセル」が選ばれる */}
          <button type="button" className="btn" onClick={onCancel}>
            キャンセル
          </button>
          <button type="button" className="btn danger" onClick={onConfirm}>
            {confirmLabel}
          </button>
        </div>
      </div>
    </dialog>
  );
};
