import React, { createContext, useCallback, useContext, useEffect, useRef, useState } from 'react';
import { Icon, type IconName } from './Icon';

/** お知らせの種類。ok＝できた、info＝途中経過、warn＝注意・一部だけ成功、err＝失敗 */
export type ToastTone = 'ok' | 'info' | 'warn' | 'err';

interface ToastApi {
  /** 画面下中央にしばらく表示する。失敗や注意のときは tone を必ず付ける */
  say: (text: string, tone?: ToastTone) => void;
}

const ToastContext = createContext<ToastApi>({ say: () => undefined });

export const useToast = (): ToastApi => useContext(ToastContext);

/** 失敗と注意は、読んで次の操作を考えられるよう長めに出す */
export const TOAST_MS: Readonly<Record<ToastTone, number>> = {
  ok: 2800,
  info: 2800,
  warn: 6000,
  err: 6000
};

const TOAST_ICONS: Readonly<Record<ToastTone, IconName | null>> = {
  ok: 'check',
  info: null,
  warn: 'alert',
  err: 'alert'
};

/** お知らせ 1 件の見た目。失敗と注意は読み上げソフトにもすぐ伝え、閉じるボタンを付ける */
export const ToastView: React.FC<{ text: string; tone: ToastTone; onClose: () => void }> = ({
  text,
  tone,
  onClose
}) => {
  const icon = TOAST_ICONS[tone];
  const needsAttention = tone === 'err' || tone === 'warn';
  return (
    <div className={`toast ${tone}`} role={needsAttention ? 'alert' : 'status'}>
      {icon && <Icon name={icon} size={16} strokeWidth={2.4} />}
      <span>{text}</span>
      {needsAttention && (
        <button type="button" className="toast-close" aria-label="お知らせを閉じる" onClick={onClose}>
          <Icon name="x" size={14} strokeWidth={2.2} />
        </button>
      )}
    </div>
  );
};

/** 画面下中央のトースト。アプリ全体を包んで使う。 */
export const ToastProvider: React.FC<{ children: React.ReactNode }> = ({ children }) => {
  const [toast, setToast] = useState<{ id: number; text: string; tone: ToastTone } | null>(null);
  const timerRef = useRef<number | null>(null);
  const idRef = useRef(0);

  const clearTimer = useCallback(() => {
    if (timerRef.current !== null) window.clearTimeout(timerRef.current);
    timerRef.current = null;
  }, []);

  const close = useCallback(() => {
    clearTimer();
    setToast(null);
  }, [clearTimer]);

  const say = useCallback(
    (text: string, tone: ToastTone = 'ok') => {
      clearTimer();
      idRef.current += 1;
      setToast({ id: idRef.current, text, tone });
      timerRef.current = window.setTimeout(() => setToast(null), TOAST_MS[tone]);
    },
    [clearTimer]
  );

  useEffect(() => clearTimer, [clearTimer]);

  return (
    <ToastContext.Provider value={{ say }}>
      {children}
      {toast && <ToastView key={toast.id} text={toast.text} tone={toast.tone} onClose={close} />}
    </ToastContext.Provider>
  );
};
