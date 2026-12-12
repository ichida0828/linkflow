import React, { useEffect, useRef } from 'react';

/**
 * 発表モードのレーザーポインター（透明な重ね窓）。
 * main から届く {visible, x, y}（x, y は 0〜1 の割合）の位置に赤い点を描く。短い残像つき。
 */

const TRAIL_LENGTH = 6;

export function LaserApp(): React.ReactElement {
  const dotRef = useRef<HTMLDivElement | null>(null);
  const trailRefs = useRef<Array<HTMLDivElement | null>>([]);
  const rootRef = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    document.documentElement.classList.add('laser-mode');
    document.body.classList.add('laser-mode');
    const reduced = window.matchMedia('(prefers-reduced-motion: reduce)').matches;
    const history: Array<{ x: number; y: number }> = [];

    const place = (el: HTMLElement | null, x: number, y: number) => {
      if (el) el.style.transform = `translate(${x}px, ${y}px) translate(-50%, -50%)`;
    };

    const unsubscribe = window.linkflow.onLaserState((state) => {
      const root = rootRef.current;
      if (root) root.classList.toggle('visible', state.visible);
      const px = state.x * window.innerWidth;
      const py = state.y * window.innerHeight;
      if (!state.visible) return;
      place(dotRef.current, px, py);
      if (reduced) return;
      history.unshift({ x: px, y: py });
      if (history.length > TRAIL_LENGTH) history.length = TRAIL_LENGTH;
      trailRefs.current.forEach((el, i) => {
        const p = history[i + 1];
        if (!el) return;
        if (p) {
          place(el, p.x, p.y);
          el.style.opacity = String(0.35 * (1 - i / TRAIL_LENGTH));
        } else {
          el.style.opacity = '0';
        }
      });
    });
    return unsubscribe;
  }, []);

  return (
    <div ref={rootRef} className="laser-root">
      {Array.from({ length: TRAIL_LENGTH - 1 }, (_, i) => (
        <div
          key={i}
          className="laser-trail"
          ref={(el) => {
            trailRefs.current[i] = el;
          }}
        />
      ))}
      <div ref={dotRef} className="laser-dot" />
    </div>
  );
}
