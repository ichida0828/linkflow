import React, { useEffect, useRef } from 'react';
import { LaserTrail, smoothToward, TRAIL_MS, TRAIL_POINTS, type LaserPoint } from './laserMotion';

/**
 * 発表モードのレーザーポインター（透明な重ね窓）。
 * main から届く {visible, x, y}（x, y は 0〜1 の割合）へ、画面の描き替えごとに赤い点を近づけて描く。
 * 届く間隔が乱れても動きがカクつかない。短い残像（先が細い 1 本の尾）つき。
 */

/** 尾の根元の太さ（px）。点より少し細くする */
const TRAIL_WIDTH = 12;
/** 目標との差がこれ（px）より小さくなったら、止まったとみなす */
const SETTLED_PX = 0.1;

export function LaserApp(): React.ReactElement {
  const dotRef = useRef<HTMLDivElement | null>(null);
  const trailRefs = useRef<Array<SVGLineElement | null>>([]);
  const rootRef = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    document.documentElement.classList.add('laser-mode');
    document.body.classList.add('laser-mode');
    const reduced = window.matchMedia('(prefers-reduced-motion: reduce)').matches;
    const trail = new LaserTrail();
    let visible = false;
    let current: LaserPoint = { x: 0.5, y: 0.5 };
    let target: LaserPoint = current;
    let frame = 0;
    let lastFrameAt = 0;
    let settledAt = 0;

    const draw = (now: number) => {
      const w = window.innerWidth;
      const h = window.innerHeight;
      if (dotRef.current) {
        dotRef.current.style.transform = `translate(${current.x * w}px, ${current.y * h}px) translate(-50%, -50%)`;
      }
      if (reduced) return;
      const points = trail.points(now);
      trailRefs.current.forEach((line, i) => {
        const a = points[i];
        const b = points[i + 1];
        if (!line || !a || !b) return;
        line.setAttribute('x1', String(a.x * w));
        line.setAttribute('y1', String(a.y * h));
        line.setAttribute('x2', String(b.x * w));
        line.setAttribute('y2', String(b.y * h));
      });
    };

    const tick = (now: number) => {
      // 止まっていたあとの最初の 1 回は、前の描画からの時間が分からないので 1 コマ分とみなす
      current = smoothToward(current, target, lastFrameAt ? now - lastFrameAt : 1000 / 60);
      lastFrameAt = now;
      const dx = (target.x - current.x) * window.innerWidth;
      const dy = (target.y - current.y) * window.innerHeight;
      if (Math.hypot(dx, dy) < SETTLED_PX) {
        current = target;
        if (!settledAt) settledAt = now;
      } else {
        settledAt = 0;
      }
      trail.push(current, now);
      draw(now);
      // 点が止まり、尾も縮みきったら描画を止める（電力のため）
      if (settledAt && now - settledAt > TRAIL_MS) {
        frame = 0;
        lastFrameAt = 0;
        return;
      }
      frame = requestAnimationFrame(tick);
    };

    const unsubscribe = window.linkflow.onLaserState((state) => {
      rootRef.current?.classList.toggle('visible', state.visible);
      const appeared = state.visible && !visible;
      visible = state.visible;
      if (!visible) return;
      target = { x: state.x, y: state.y };
      if (appeared || state.jump) {
        // 出した直後や画面を移したときは、前の位置から滑らせずにその場へ置く
        current = target;
        trail.clear();
        const now = performance.now();
        trail.push(current, now);
        draw(now);
      }
      settledAt = 0;
      if (!frame) frame = requestAnimationFrame(tick);
    });
    return () => {
      unsubscribe();
      if (frame) cancelAnimationFrame(frame);
    };
  }, []);

  return (
    <div ref={rootRef} className="laser-root">
      <svg className="laser-trail" aria-hidden="true">
        {Array.from({ length: TRAIL_POINTS - 1 }, (_, i) => (
          <line
            key={i}
            strokeWidth={TRAIL_WIDTH * (1 - i / (TRAIL_POINTS - 1))}
            ref={(el) => {
              trailRefs.current[i] = el;
            }}
          />
        ))}
      </svg>
      <div ref={dotRef} className="laser-dot" />
    </div>
  );
}
