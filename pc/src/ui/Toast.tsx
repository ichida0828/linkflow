import React, { createContext, useCallback, useContext, useEffect, useRef, useState } from 'react';
import { Icon } from './Icon';

interface ToastApi {
  /** 画面下中央にしばらく表示する */
  say: (text: string) => void;
}

const ToastContext = createContext<ToastApi>({ say: () => undefined });

export const useToast = (): ToastApi => useContext(ToastContext);

const TOAST_MS = 2800;

/** 画面下中央のトースト。アプリ全体を包んで使う。 */
export const ToastProvider: React.FC<{ children: React.ReactNode }> = ({ children }) => {
  const [text, setText] = useState<string | null>(null);
  const timerRef = useRef<number | null>(null);

  const say = useCallback((next: string) => {
    if (timerRef.current !== null) window.clearTimeout(timerRef.current);
    setText(next);
    timerRef.current = window.setTimeout(() => setText(null), TOAST_MS);
  }, []);

  useEffect(
    () => () => {
      if (timerRef.current !== null) window.clearTimeout(timerRef.current);
    },
    []
  );

  return (
    <ToastContext.Provider value={{ say }}>
      {children}
      {text !== null && (
        <div className="toast" role="status">
          <Icon name="check" size={16} strokeWidth={2.6} />
          {text}
        </div>
      )}
    </ToastContext.Provider>
  );
};
