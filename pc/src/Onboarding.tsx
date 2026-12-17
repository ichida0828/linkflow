import React, { useEffect, useRef, useState } from 'react';
import { FEATURES } from './edition';
import { Icon, type IconName } from './ui/Icon';

interface OnboardingProps {
  paired: boolean;
  onClose: () => void;
  onOpenPairing: () => void;
}

interface Card {
  icon: IconName;
  title: string;
  desc?: string;
}

/** 4 枚目の画面紹介。画面名とアイコンは App.tsx の NAV_ITEMS と同じ（Store 版では「スマホ操作」を出さない）。 */
const SCREENS: ReadonlyArray<{ icon: IconName; label: string; desc: string }> = [
  { icon: 'send', label: '送信', desc: 'ファイルや URL をスマホへ' },
  { icon: 'photos', label: '写真', desc: 'スマホの最近の写真' },
  { icon: 'clip', label: 'クリップボードと通知', desc: '履歴と通知への返信' },
  ...(FEATURES.phoneControlTab
    ? [{ icon: 'phone' as IconName, label: 'スマホ操作', desc: 'カーソル移動や画面ミラー' }]
    : [])
];

const CARDS: ReadonlyArray<Card> = [
  {
    icon: 'link',
    title: 'LinkFlow へようこそ',
    desc: 'PC とスマホをつないで、写真・ファイル・クリップボード・通知をやり取りできます。'
  },
  {
    icon: 'device',
    title: 'スマホとつなぐ',
    desc: 'スマホに LinkFlow を入れて、ペアリング画面に出る QR コードを読み取ります。'
  },
  {
    icon: 'wifi',
    title: 'あとは自動でつながる',
    desc: '同じ Wi-Fi、テザリング、暗号化した中継の順に自動で切り替わります。外出先でも使えます。'
  },
  { icon: 'gear', title: '画面の紹介' }
];

export const Onboarding: React.FC<OnboardingProps> = ({ paired, onClose, onOpenPairing }) => {
  const [index, setIndex] = useState(0);
  const cardRef = useRef<HTMLDivElement>(null);
  const primaryRef = useRef<HTMLButtonElement>(null);
  const last = index === CARDS.length - 1;
  const card = CARDS[index];

  const next = () => setIndex((i) => Math.min(i + 1, CARDS.length - 1));
  const prev = () => setIndex((i) => Math.max(i - 1, 0));

  // ページが変わるたびに主ボタンへフォーカス（開いた直後も含む）
  useEffect(() => {
    primaryRef.current?.focus();
  }, [index]);

  const onKeyDown = (e: React.KeyboardEvent<HTMLDivElement>) => {
    if (e.key === 'Escape') {
      e.preventDefault();
      onClose();
    } else if (e.key === 'ArrowRight') {
      e.preventDefault();
      next();
    } else if (e.key === 'ArrowLeft') {
      e.preventDefault();
      prev();
    } else if (e.key === 'Tab') {
      const items = Array.from(
        cardRef.current?.querySelectorAll<HTMLElement>('button:not(:disabled)') ?? []
      );
      if (items.length === 0) return;
      const first = items[0];
      const lastItem = items[items.length - 1];
      const active = document.activeElement;
      if (e.shiftKey && (active === first || !cardRef.current?.contains(active))) {
        e.preventDefault();
        lastItem.focus();
      } else if (!e.shiftKey && (active === lastItem || !cardRef.current?.contains(active))) {
        e.preventDefault();
        first.focus();
      }
    }
  };

  return (
    <div className="onb-backdrop">
      <div
        ref={cardRef}
        className="onb-card"
        role="dialog"
        aria-modal="true"
        aria-labelledby="onb-title"
        onKeyDown={onKeyDown}
      >
        <div className="onb-top">
          {!last && (
            <button type="button" className="onb-skip" onClick={onClose}>
              スキップ
            </button>
          )}
        </div>
        <div className="onb-page" key={index}>
          <div className="onb-icon">
            <Icon name={card.icon} size={36} strokeWidth={1.8} />
          </div>
          <h2 id="onb-title" className="onb-title">
            {card.title}
          </h2>
          {card.desc && <p className="onb-desc">{card.desc}</p>}
          {last && (
            <>
              <ul className="onb-screens">
                {SCREENS.map((s) => (
                  <li key={s.label} className="onb-screen">
                    <span className="onb-screen-icon">
                      <Icon name={s.icon} size={18} strokeWidth={1.9} />
                    </span>
                    <span className="onb-screen-text">
                      <span className="onb-screen-label">{s.label}</span>
                      <span className="onb-screen-desc">{s.desc}</span>
                    </span>
                  </li>
                ))}
              </ul>
              <p className="onb-note">このガイドは設定からいつでも開けます</p>
            </>
          )}
        </div>
        <div className="onb-foot">
          <div className="onb-dots" aria-label={`${index + 1} / ${CARDS.length} ページ`}>
            {CARDS.map((c, i) => (
              <span key={c.title} className={`onb-dot${i === index ? ' on' : ''}`} />
            ))}
          </div>
          <div className="onb-actions">
            {!last && (
              <button ref={primaryRef} type="button" className="btn pri" onClick={next}>
                次へ
              </button>
            )}
            {last && !paired && (
              <>
                <button type="button" className="btn" onClick={onClose}>
                  あとで
                </button>
                <button ref={primaryRef} type="button" className="btn pri" onClick={onOpenPairing}>
                  ペアリングへ進む
                </button>
              </>
            )}
            {last && paired && (
              <button ref={primaryRef} type="button" className="btn pri" onClick={onClose}>
                はじめる
              </button>
            )}
          </div>
        </div>
      </div>
    </div>
  );
};
