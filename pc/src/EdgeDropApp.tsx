import React, { useEffect, useRef, useState } from 'react';
import { Icon } from './ui/Icon';

/**
 * 画面端ドロップバー（透明ウィンドウ）。
 * 畳んだ状態は細い青い帯。マウスやドラッグが来ると、まずウィンドウを展開サイズにしてから、
 * 中の要素を「帯の位置・大きさ」から展開サイズへ CSS transition で広げる。
 * 格納するときは先に帯の形へ縮めてから、ウィンドウを小さくする。
 */

// electron/edgeDropWindow.ts の COLLAPSED_WIDTH / EXPANDED_WIDTH と同じ値（レンダラーから electron は読めないので写している）
const COLLAPSED_WIDTH = 10;
const EXPANDED_WIDTH = 260;
const DEFAULT_BAR_HEIGHT = 180;
// 要素の展開サイズの余白（画面端側は影が切れないよう広めに取る）
const OPEN_MARGIN_EDGE = 12;
const OPEN_MARGIN_INNER = 6;
const OPEN_MARGIN_VERTICAL = 8;
// CSS の transition 時間（styles.css の .edge-bar.animated と合わせる）
const ANIMATION_MS = 330;

type Phase = 'idle' | 'opening' | 'open' | 'closing';
type View = 'prompt' | 'sending' | 'done' | 'warn' | 'error';

interface EdgeLayout {
  side: 'right' | 'left';
  verticalPos: number;
  barHeight: number;
}

const wait = (ms: number) => new Promise<void>((resolve) => window.setTimeout(resolve, ms));
const nextFrame = () => new Promise<void>((resolve) => window.requestAnimationFrame(() => resolve()));

/** 畳んだ帯・展開サイズそれぞれの位置と大きさ。% は常にウィンドウ自身の大きさに対する値なので、ウィンドウの拡縮に自動で追従する。 */
function computeBarStyle(layout: EdgeLayout, open: boolean): React.CSSProperties {
  const right = layout.side === 'right';
  const ratio = Math.max(0, Math.min(100, layout.verticalPos)) / 100;
  if (open) {
    return {
      left: right ? OPEN_MARGIN_INNER : OPEN_MARGIN_EDGE,
      top: OPEN_MARGIN_VERTICAL,
      width: `calc(100% - ${OPEN_MARGIN_INNER + OPEN_MARGIN_EDGE}px)`,
      height: `calc(100% - ${OPEN_MARGIN_VERTICAL * 2}px)`,
      borderRadius: 22
    };
  }
  // 畳んだ帯: 展開ウィンドウの中でも画面上の同じ位置（main 側 computeBounds の y の式と同じ比率）に置く
  return {
    left: right ? `calc(100% - ${COLLAPSED_WIDTH}px)` : 0,
    top: `calc((100% - ${layout.barHeight}px) * ${ratio})`,
    width: COLLAPSED_WIDTH,
    height: layout.barHeight,
    borderRadius: right ? '6px 0 0 6px' : '0 6px 6px 0'
  };
}

export const EdgeDropApp: React.FC = () => {
  const [layout, setLayout] = useState<EdgeLayout>({
    side: 'right',
    verticalPos: 100,
    barHeight: DEFAULT_BAR_HEIGHT
  });
  const [phase, setPhase] = useState<Phase>('idle');
  const [dragging, setDragging] = useState(false);
  const [view, setView] = useState<View>('prompt');
  const [message, setMessage] = useState('');
  const [detail, setDetail] = useState('');
  const phaseRef = useRef<Phase>('idle');
  const tokenRef = useRef(0);
  const sendingRef = useRef(false);
  const collapseTimerRef = useRef<number | null>(null);

  const changePhase = (next: Phase) => {
    phaseRef.current = next;
    setPhase(next);
  };

  useEffect(() => {
    let mounted = true;
    const apply = (s: { settings: { edgeDropSide: 'right' | 'left'; edgeDropVerticalPos: number; edgeDropHeight: number } }) => {
      if (!mounted) return;
      const nextSide: 'right' | 'left' = s.settings.edgeDropSide === 'left' ? 'left' : 'right';
      const nextVPos = s.settings.edgeDropVerticalPos;
      const nextHeight = s.settings.edgeDropHeight;
      setLayout((prev) =>
        prev.side === nextSide && prev.verticalPos === nextVPos && prev.barHeight === nextHeight
          ? prev
          : { side: nextSide, verticalPos: nextVPos, barHeight: nextHeight }
      );
    };
    void window.linkflow.getState().then(apply);
    const unsubscribe = window.linkflow.onStateUpdated(apply);
    return () => {
      mounted = false;
      unsubscribe();
    };
  }, []);

  const cancelCollapse = () => {
    if (collapseTimerRef.current !== null) {
      window.clearTimeout(collapseTimerRef.current);
      collapseTimerRef.current = null;
    }
  };

  /** ウィンドウが展開サイズになるまで待つ（最大 250ms） */
  const waitForWindowResize = async () => {
    const started = performance.now();
    while (window.innerWidth < EXPANDED_WIDTH - 4 && performance.now() - started < 250) {
      await nextFrame();
    }
  };

  const expand = async () => {
    cancelCollapse();
    const current = phaseRef.current;
    if (current === 'open' || current === 'opening') return;
    const token = ++tokenRef.current;
    if (current === 'closing') {
      // ウィンドウはまだ展開サイズのまま。そのまま広げ直す
      changePhase('open');
      return;
    }
    changePhase('opening');
    await window.linkflow.edgeDropSetExpanded(true);
    await waitForWindowResize();
    // 帯の姿のままウィンドウが大きくなった状態を 1 フレーム描いてから広げる
    await nextFrame();
    await nextFrame();
    if (token !== tokenRef.current) return;
    changePhase('open');
  };

  const collapse = async () => {
    cancelCollapse();
    const current = phaseRef.current;
    if (current === 'idle' || current === 'closing') return;
    const token = ++tokenRef.current;
    setDragging(false);
    if (current === 'opening') {
      // まだ広げ始める前: そのままウィンドウを戻す
      await wait(0);
      if (token !== tokenRef.current) return;
      changePhase('idle');
      await window.linkflow.edgeDropSetExpanded(false);
      return;
    }
    changePhase('closing');
    await wait(ANIMATION_MS);
    if (token !== tokenRef.current) return;
    changePhase('idle');
    await window.linkflow.edgeDropSetExpanded(false);
  };

  const scheduleCollapse = (delayMs = 180) => {
    cancelCollapse();
    if (sendingRef.current) return;
    collapseTimerRef.current = window.setTimeout(() => {
      collapseTimerRef.current = null;
      void collapse();
    }, delayMs);
  };

  const handleDrop = async (e: React.DragEvent<HTMLDivElement>) => {
    e.preventDefault();
    cancelCollapse();
    setDragging(false);

    const files = Array.from(e.dataTransfer.files);
    const paths = window.linkflow.getDropFilePaths(files);
    if (paths.length === 0) {
      setView('error');
      setMessage('ファイルを認識できませんでした');
      setDetail('');
      window.setTimeout(() => {
        setView('prompt');
        scheduleCollapse(200);
      }, 1500);
      return;
    }

    sendingRef.current = true;
    setView('sending');
    setMessage(`${paths.length} 件を送信中...`);
    setDetail('');
    try {
      const results = await window.linkflow.sendFiles(paths);
      const ok = results.filter((r) => r.status === 'success').length;
      if (ok === results.length) {
        setView('done');
        setMessage('送信しました');
        setDetail(results.length > 1 ? `${ok} 件` : '');
      } else {
        setView('warn');
        setMessage(`${ok} / ${results.length} 件を送信しました`);
        setDetail('失敗したものは送受信履歴で確認できます');
      }
    } catch (err) {
      setView('error');
      setMessage(err instanceof Error ? err.message : '送信に失敗しました');
      setDetail('');
    } finally {
      sendingRef.current = false;
      window.setTimeout(() => {
        setView('prompt');
        scheduleCollapse(200);
      }, 1600);
    }
  };

  const isOpen = phase === 'open';
  // ウィンドウの拡縮中（idle / opening）は動かさない。広げる・縮める間だけ transition を効かせる。
  const animated = phase === 'open' || phase === 'closing';
  const hot = dragging || view === 'done';

  let icon: React.ReactNode;
  let textColor: string | undefined;
  if (view === 'done') {
    icon = <Icon name="check" size={36} strokeWidth={2.4} color="var(--ok)" />;
    textColor = 'var(--ok-text)';
  } else if (view === 'warn') {
    icon = <Icon name="alert" size={36} strokeWidth={2} color="var(--warn-text)" />;
    textColor = 'var(--warn-text)';
  } else if (view === 'error') {
    icon = <Icon name="alert" size={36} strokeWidth={2} color="var(--err-text)" />;
    textColor = 'var(--err-text)';
  } else {
    icon = <Icon name="sendPhone" size={36} strokeWidth={1.8} />;
  }

  return (
    <div className="edge-root">
      <div
        className={`edge-bar${animated ? ' animated' : ''}${isOpen ? ' open' : ''}${hot ? ' hot' : ''}`}
        style={computeBarStyle(layout, isOpen)}
        role="region"
        aria-label="ファイルをここへドロップしてスマホへ送信"
        onMouseEnter={() => void expand()}
        onMouseLeave={() => scheduleCollapse(180)}
        onDragEnter={(e) => {
          e.preventDefault();
          void expand();
          setDragging(true);
        }}
        onDragOver={(e) => {
          e.preventDefault();
          cancelCollapse();
          setDragging(true);
        }}
        onDragLeave={() => scheduleCollapse(180)}
        onDrop={(e) => void handleDrop(e)}
      >
        <div className="edge-inner" style={{ color: textColor ?? 'var(--pri-text)' }}>
          {icon}
          {view === 'prompt' ? (
            <span className="edge-text">
              ここへドロップで
              <br />
              スマホへ送信
            </span>
          ) : (
            <span className="edge-text">
              {message}
              {detail && (
                <>
                  <br />
                  <span className="edge-sub">{detail}</span>
                </>
              )}
            </span>
          )}
        </div>
      </div>
    </div>
  );
};
