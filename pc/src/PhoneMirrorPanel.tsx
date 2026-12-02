import React, { useEffect, useRef, useState } from 'react';
import type { PhoneGlobalActionCommand, ScreenQuality } from '../electron/protocol';
import type { LinkFlowStateSnapshot, ScrcpyStatus } from '../electron/types';

interface PhoneMirrorPanelProps {
  state: LinkFlowStateSnapshot;
}

type MirrorMode = 'standard' | 'scrcpy';

interface PointerStart {
  xRatio: number;
  yRatio: number;
  clientX: number;
  clientY: number;
  timestamp: number;
}

function clamp01(value: number): number {
  if (!Number.isFinite(value)) return 0;
  return Math.max(0, Math.min(1, value));
}

function formatScreenStopReason(reason: string | null): string | null {
  if (!reason) return null;
  switch (reason) {
    case 'user_denied':
      return 'スマホ側で画面共有が拒否されました。開始時にもう一度「今すぐ開始 / 許可」を押してください。';
    case 'user_cancelled':
      return 'スマホ側の画面共有確認ダイアログがキャンセルされました。';
    case 'ws_connect_failed':
      return 'スマホから PC への映像ストリーム接続に失敗しました（Windows ファイアウォールや同一ネットワーク設定を確認してください）。';
    case 'media_projection_failed':
    case 'media_projection_unavailable':
      return 'Android の画面キャプチャを開始できませんでした。';
    case 'virtual_display_failed':
      return '仮想ディスプレイの生成に失敗しました。';
    case 'not_paired_or_no_host':
      return 'PC の接続先アドレスが未確定です。再接続してからお試しください。';
    case 'stopped_by_request':
      return 'ミラーリングを停止しました。';
    case 'projection_stopped':
      return 'スマホ側で画面共有が停止されました。';
    default:
      return reason;
  }
}

function formatErrorMessage(err: unknown): string {
  const raw = err instanceof Error ? err.message : String(err);
  if (raw.includes('accessibility_disabled')) {
    return 'Android 側の「ユーザー補助サービス」が無効です。スマホの設定 → ユーザー補助から LinkFlow を有効にしてください。';
  }
  return raw;
}

const GLOBAL_BUTTONS: Array<{ command: PhoneGlobalActionCommand; label: string }> = [
  { command: 'back', label: '戻る' },
  { command: 'home', label: 'ホーム' },
  { command: 'recents', label: '履歴' },
  { command: 'notifications', label: '通知バー' },
  { command: 'lock_screen', label: '画面ロック' }
];

export const PhoneMirrorPanel: React.FC<PhoneMirrorPanelProps> = ({ state }) => {
  const [mode, setMode] = useState<MirrorMode>('scrcpy');
  const [quality, setQuality] = useState<ScreenQuality>('normal');
  const [mirrorBusy, setMirrorBusy] = useState(false);
  const [textInput, setTextInput] = useState('');
  const [sendingText, setSendingText] = useState(false);
  const [feedback, setFeedback] = useState<string | null>(null);
  const [hasFrame, setHasFrame] = useState(false);
  const [frameResolution, setFrameResolution] = useState<{ width: number; height: number } | null>(
    null
  );
  const [frameCount, setFrameCount] = useState(0);
  const [scrcpyStatus, setScrcpyStatus] = useState<ScrcpyStatus>(state.scrcpyStatus);
  const [scrcpyBusy, setScrcpyBusy] = useState(false);
  const [adbAddressInput, setAdbAddressInput] = useState(state.settings.wirelessAdbAddress || '');
  const [showAdbPairForm, setShowAdbPairForm] = useState(false);
  const [adbPairAddrInput, setAdbPairAddrInput] = useState('');
  const [adbPairCodeInput, setAdbPairCodeInput] = useState('');

  const canvasRef = useRef<HTMLCanvasElement | null>(null);
  const pointerStartRef = useRef<PointerStart | null>(null);
  const decodingRef = useRef(false);

  useEffect(() => {
    setScrcpyStatus(state.scrcpyStatus);
  }, [state.scrcpyStatus]);

  useEffect(() => {
    if (state.settings.wirelessAdbAddress) {
      setAdbAddressInput(state.settings.wirelessAdbAddress);
    }
  }, [state.settings.wirelessAdbAddress]);

  useEffect(() => {
    if (!state.phoneScreenState.active) {
      setHasFrame(false);
    }
  }, [state.phoneScreenState.active]);

  useEffect(() => {
    if (mode !== 'scrcpy') return;
    void window.linkflow
      .getScrcpyStatus()
      .then((status) => setScrcpyStatus(status))
      .catch(() => undefined);
  }, [mode]);

  useEffect(() => {
    let active = true;
    const unsubscribe = window.linkflow.onPhoneScreenFrame((frame) => {
      if (!active || decodingRef.current) return;
      const canvas = canvasRef.current;
      if (!canvas) return;
      decodingRef.current = true;
      const blob = new Blob([new Uint8Array(frame.data)], { type: 'image/jpeg' });

      void createImageBitmap(blob)
        .then((bitmap) => {
          if (!active || !canvasRef.current) {
            bitmap.close();
            return;
          }
          const target = canvasRef.current;
          if (target.width !== bitmap.width || target.height !== bitmap.height) {
            target.width = bitmap.width;
            target.height = bitmap.height;
          }
          const ctx = target.getContext('2d');
          if (ctx) {
            ctx.drawImage(bitmap, 0, 0);
          }
          bitmap.close();
          setHasFrame(true);
          setFrameResolution({ width: frame.width, height: frame.height });
          setFrameCount((prev) => prev + 1);
        })
        .catch(() => {
          // 破損フレームは無視
        })
        .finally(() => {
          decodingRef.current = false;
        });
    });

    return () => {
      active = false;
      unsubscribe();
    };
  }, []);

  const showToast = (msg: string) => {
    setFeedback(msg);
    setTimeout(() => {
      setFeedback((prev) => (prev === msg ? null : prev));
    }, 3500);
  };

  const handleStartMirror = async (targetQuality: ScreenQuality = quality) => {
    setMirrorBusy(true);
    try {
      const res = await window.linkflow.startPhoneScreenMirror(targetQuality);
      showToast(
        res.active
          ? 'スマホ側へ画面ミラーリング開始を要求しました（初回はスマホで画面共有を許可してください）'
          : 'ミラーリング開始に失敗しました'
      );
    } catch (err) {
      showToast(formatErrorMessage(err));
    } finally {
      setMirrorBusy(false);
    }
  };

  const handleStopMirror = async () => {
    setMirrorBusy(true);
    try {
      await window.linkflow.stopPhoneScreenMirror();
      showToast('スマホ画面ミラーリングを停止しました');
    } catch (err) {
      showToast(formatErrorMessage(err));
    } finally {
      setMirrorBusy(false);
    }
  };

  const handleChangeQuality = async (nextQuality: ScreenQuality) => {
    setQuality(nextQuality);
    if (state.phoneScreenState.active) {
      await handleStartMirror(nextQuality);
    }
  };

  const computeRatioFromPointer = (
    e: React.PointerEvent<HTMLCanvasElement>
  ): { xRatio: number; yRatio: number } => {
    const rect = e.currentTarget.getBoundingClientRect();
    const width = Math.max(1, rect.width);
    const height = Math.max(1, rect.height);
    return {
      xRatio: clamp01((e.clientX - rect.left) / width),
      yRatio: clamp01((e.clientY - rect.top) / height)
    };
  };

  const handleCanvasPointerDown = (e: React.PointerEvent<HTMLCanvasElement>) => {
    if (!state.pairedDevice || e.button !== 0) return;
    const { xRatio, yRatio } = computeRatioFromPointer(e);
    pointerStartRef.current = {
      xRatio,
      yRatio,
      clientX: e.clientX,
      clientY: e.clientY,
      timestamp: Date.now()
    };
    try {
      e.currentTarget.setPointerCapture(e.pointerId);
    } catch {
      // 未対応環境は無視
    }
  };

  const handleCanvasPointerUp = async (e: React.PointerEvent<HTMLCanvasElement>) => {
    const start = pointerStartRef.current;
    pointerStartRef.current = null;
    if (!start || !state.pairedDevice) return;

    try {
      e.currentTarget.releasePointerCapture(e.pointerId);
    } catch {
      // ignore
    }

    const end = computeRatioFromPointer(e);
    const distPx = Math.hypot(e.clientX - start.clientX, e.clientY - start.clientY);
    const elapsedMs = Date.now() - start.timestamp;

    try {
      if (distPx > 12) {
        const durationMs = Math.max(150, Math.min(800, elapsedMs));
        await window.linkflow.sendPhoneControl({
          action: 'swipe',
          startXRatio: start.xRatio,
          startYRatio: start.yRatio,
          endXRatio: end.xRatio,
          endYRatio: end.yRatio,
          durationMs
        });
      } else if (elapsedMs >= 450) {
        await window.linkflow.sendPhoneControl({
          action: 'long_press',
          xRatio: start.xRatio,
          yRatio: start.yRatio,
          durationMs: 600
        });
      } else {
        await window.linkflow.sendPhoneControl({
          action: 'tap',
          xRatio: start.xRatio,
          yRatio: start.yRatio
        });
      }
    } catch (err) {
      showToast(formatErrorMessage(err));
    }
  };

  const handleGlobalAction = async (command: PhoneGlobalActionCommand) => {
    try {
      await window.linkflow.sendPhoneControl({ action: 'global_action', command });
    } catch (err) {
      showToast(formatErrorMessage(err));
    }
  };

  const handleSendText = async (e: React.FormEvent) => {
    e.preventDefault();
    const text = textInput;
    if (!text) return;
    setSendingText(true);
    try {
      await window.linkflow.sendPhoneControl({ action: 'text_input', text });
      setTextInput('');
      showToast('スマホへテキスト入力を送信しました');
    } catch (err) {
      showToast(formatErrorMessage(err));
    } finally {
      setSendingText(false);
    }
  };

  const handleLaunchScrcpy = async () => {
    setScrcpyBusy(true);
    try {
      const next = await window.linkflow.launchScrcpy();
      setScrcpyStatus(next);
      showToast('scrcpy を起動しました');
    } catch (err) {
      showToast(err instanceof Error ? err.message : String(err));
      const refreshed = await window.linkflow.getScrcpyStatus().catch(() => null);
      if (refreshed) setScrcpyStatus(refreshed);
    } finally {
      setScrcpyBusy(false);
    }
  };

  const handleStopScrcpy = async () => {
    setScrcpyBusy(true);
    try {
      const next = await window.linkflow.stopScrcpy();
      setScrcpyStatus(next);
      showToast('scrcpy を終了しました');
    } catch (err) {
      showToast(err instanceof Error ? err.message : String(err));
    } finally {
      setScrcpyBusy(false);
    }
  };

  const handleRefreshScrcpy = async () => {
    setScrcpyBusy(true);
    try {
      const next = await window.linkflow.getScrcpyStatus();
      setScrcpyStatus(next);
    } finally {
      setScrcpyBusy(false);
    }
  };

  const handleLaunchScrcpyCursor = async () => {
    setScrcpyBusy(true);
    try {
      const next = await window.linkflow.launchScrcpyCursor();
      setScrcpyStatus(next);
      showToast('UHID シームレスカーソルを起動しました（左 Alt キーで PC 側へ戻ります）');
    } catch (err) {
      showToast(err instanceof Error ? err.message : String(err));
      const refreshed = await window.linkflow.getScrcpyStatus().catch(() => null);
      if (refreshed) setScrcpyStatus(refreshed);
    } finally {
      setScrcpyBusy(false);
    }
  };

  const handleStopScrcpyCursor = async () => {
    setScrcpyBusy(true);
    try {
      const next = await window.linkflow.stopScrcpyCursor();
      setScrcpyStatus(next);
      showToast('UHID シームレスカーソルを停止しました');
    } catch (err) {
      showToast(err instanceof Error ? err.message : String(err));
    } finally {
      setScrcpyBusy(false);
    }
  };

  const handleAdbConnect = async () => {
    const addr = adbAddressInput.trim();
    if (!addr) {
      showToast('接続先の IP:ポート（例: 192.168.11.20:5555）を入力してください');
      return;
    }
    setScrcpyBusy(true);
    try {
      const next = await window.linkflow.adbConnect(addr);
      setScrcpyStatus(next);
      showToast(`ADB 接続しました: ${addr}`);
    } catch (err) {
      showToast(err instanceof Error ? err.message : String(err));
    } finally {
      setScrcpyBusy(false);
    }
  };

  const handleAdbDisconnect = async () => {
    setScrcpyBusy(true);
    try {
      const next = await window.linkflow.adbDisconnect();
      setScrcpyStatus(next);
      showToast('ワイヤレス ADB 接続を切断しました');
    } catch (err) {
      showToast(err instanceof Error ? err.message : String(err));
    } finally {
      setScrcpyBusy(false);
    }
  };

  const handleAdbEnableTcpip = async () => {
    setScrcpyBusy(true);
    try {
      const targetIp = state.connection.activeHost ?? state.pairedDevice?.lastLanIp ?? undefined;
      const res = await window.linkflow.adbEnableTcpip(targetIp);
      setScrcpyStatus(res.status);
      if (res.address) setAdbAddressInput(res.address);
      showToast(res.detail);
    } catch (err) {
      showToast(err instanceof Error ? err.message : String(err));
    } finally {
      setScrcpyBusy(false);
    }
  };

  const handleAdbPair = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!adbPairAddrInput.trim() || !adbPairCodeInput.trim()) return;
    setScrcpyBusy(true);
    try {
      const res = await window.linkflow.adbPair(adbPairAddrInput.trim(), adbPairCodeInput.trim());
      setAdbPairCodeInput('');
      setShowAdbPairForm(false);
      showToast(`ペアリング成功: ${res.output}`);
    } catch (err) {
      showToast(err instanceof Error ? err.message : String(err));
    } finally {
      setScrcpyBusy(false);
    }
  };

  const displayWidth = frameResolution?.width || state.phoneScreenState.width;
  const displayHeight = frameResolution?.height || state.phoneScreenState.height;

  return (
    <div>
      {/* モード切替カード */}
      <div className="card">
        <div className="row" style={{ justifyContent: 'space-between', flexWrap: 'wrap', gap: 10 }}>
          <div className="row" style={{ gap: 8, flexWrap: 'wrap' }}>
            <button
              className={`btn ${mode === 'scrcpy' ? 'btn-primary' : ''}`}
              type="button"
              onClick={() => setMode('scrcpy')}
            >
              ワイヤレス ADB / scrcpy（PayPay対応・推奨）
            </button>
            <button
              className={`btn ${mode === 'standard' ? 'btn-primary' : ''}`}
              type="button"
              onClick={() => setMode('standard')}
            >
              ユーザー補助モード（PayPay制限あり）
            </button>
          </div>

          <div className="pill">
            <span
              className={`pill-dot ${
                mode === 'standard'
                  ? state.phoneScreenState.active
                    ? 'ok'
                    : ''
                  : scrcpyStatus.running || scrcpyStatus.cursorRunning
                    ? 'ok'
                    : ''
              }`}
            />
            {mode === 'standard'
              ? state.phoneScreenState.active
                ? `ミラーリング中${displayWidth > 0 ? ` (${displayWidth}×${displayHeight})` : ''}`
                : '停止中'
              : scrcpyStatus.running
                ? 'scrcpy 画面操作中'
                : scrcpyStatus.cursorRunning
                  ? 'UHID カーソル稼働中'
                  : 'scrcpy 待機中'}
          </div>
        </div>

        {feedback && (
          <div className="pill" style={{ marginTop: 12, borderRadius: 8 }}>
            {feedback}
          </div>
        )}
      </div>

      {mode === 'standard' ? (
        <div className="card">
          <div
            className="row"
            style={{ justifyContent: 'space-between', flexWrap: 'wrap', marginBottom: 12 }}
          >
            <div className="row" style={{ gap: 8, flexWrap: 'wrap' }}>
              <button
                className="btn btn-primary"
                type="button"
                disabled={!state.pairedDevice || mirrorBusy || state.phoneScreenState.active}
                onClick={() => void handleStartMirror(quality)}
              >
                {mirrorBusy ? '処理中...' : 'ミラーリング開始'}
              </button>
              <button
                className="btn btn-danger"
                type="button"
                disabled={!state.pairedDevice || mirrorBusy || !state.phoneScreenState.active}
                onClick={() => void handleStopMirror()}
              >
                停止
              </button>
            </div>

            <div className="row" style={{ gap: 8 }}>
              <span className="muted">画質:</span>
              <select
                className="select"
                style={{ width: 170 }}
                value={quality}
                onChange={(e) =>
                  void handleChangeQuality(e.target.value === 'low' ? 'low' : 'normal')
                }
              >
                <option value="normal">標準（高精細）</option>
                <option value="low">省データ（5G向け）</option>
              </select>
            </div>
          </div>

          {state.phoneScreenState.reason && !state.phoneScreenState.active && (
            <div className="muted" style={{ marginBottom: 10 }}>
              停止理由: {formatScreenStopReason(state.phoneScreenState.reason)}
            </div>
          )}

          {/* ライブ画面キャンバス＋操作パネル */}
          <div
            style={{
              display: 'grid',
              gridTemplateColumns: 'minmax(260px, 380px) 1fr',
              gap: 16,
              alignItems: 'start'
            }}
          >
            <div
              style={{
                background: '#050914',
                border: '1px solid var(--border)',
                borderRadius: 12,
                padding: 8,
                display: 'flex',
                flexDirection: 'column',
                alignItems: 'center',
                justifyContent: 'center',
                minHeight: 360,
                position: 'relative'
              }}
            >
              <canvas
                ref={canvasRef}
                onPointerDown={handleCanvasPointerDown}
                onPointerUp={(e) => void handleCanvasPointerUp(e)}
                style={{
                  maxWidth: '100%',
                  maxHeight: 540,
                  width: hasFrame ? 'auto' : '100%',
                  height: hasFrame ? 'auto' : 320,
                  borderRadius: 8,
                  cursor: state.pairedDevice ? 'crosshair' : 'not-allowed',
                  touchAction: 'none',
                  display: hasFrame ? 'block' : 'none'
                }}
              />
              {!hasFrame && (
                <div className="muted" style={{ textAlign: 'center', padding: 16, lineHeight: 1.7 }}>
                  {state.pairedDevice
                    ? '「ミラーリング開始」を押すと、ここにスマホ画面がリアルタイム表示されます。\nクリックでタップ、長押し（0.45秒以上）で長押し、ドラッグでスワイプできます。'
                    : '先に「ペアリング」タブからスマホと接続してください。'}
                </div>
              )}
              {hasFrame && (
                <div className="muted" style={{ marginTop: 6, fontSize: 11 }}>
                  クリック=タップ / 長押し=長押し / ドラッグ=スワイプ（受信フレーム: {frameCount}）
                </div>
              )}
            </div>

            <div style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
              <div>
                <div style={{ fontWeight: 600, marginBottom: 8 }}>ナビゲーション／システム操作</div>
                <div className="row" style={{ flexWrap: 'wrap', gap: 8 }}>
                  {GLOBAL_BUTTONS.map((btn) => (
                    <button
                      key={btn.command}
                      className="btn"
                      type="button"
                      disabled={!state.pairedDevice}
                      onClick={() => void handleGlobalAction(btn.command)}
                    >
                      {btn.label}
                    </button>
                  ))}
                </div>
              </div>

              <div>
                <div style={{ fontWeight: 600, marginBottom: 8 }}>スマホへ文字入力</div>
                <form className="row" onSubmit={(e) => void handleSendText(e)}>
                  <input
                    className="input"
                    placeholder="スマホのフォーカス中入力欄へテキストを送信..."
                    value={textInput}
                    disabled={!state.pairedDevice}
                    onChange={(e) => setTextInput(e.target.value)}
                  />
                  <button
                    className="btn btn-primary"
                    type="submit"
                    disabled={!state.pairedDevice || sendingText || textInput.length === 0}
                  >
                    {sendingText ? '送信中...' : '送信'}
                  </button>
                </form>
                <div className="muted" style={{ marginTop: 6 }}>
                  ※ 文字入力やタップ／スワイプの遠隔操作には、Android 側で LinkFlow のユーザー補助サービスを有効にする必要があります。
                </div>
              </div>
            </div>
          </div>
        </div>
      ) : (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
          <div className="card">
            <div
              className="row"
              style={{ justifyContent: 'space-between', flexWrap: 'wrap', marginBottom: 14, gap: 10 }}
            >
              <div>
                <h2 className="card-title" style={{ margin: 0 }}>
                  ワイヤレス ADB / scrcpy（PayPay 両立・推奨）
                </h2>
                <div className="muted" style={{ marginTop: 4 }}>
                  ユーザー補助 OFF のまま 60fps 画面操作と UHID シームレスカーソル（日本語入力対応）を利用します
                </div>
              </div>

              <div className="row" style={{ gap: 8, flexWrap: 'wrap' }}>
                <button
                  className="btn"
                  type="button"
                  disabled={scrcpyBusy}
                  onClick={() => void handleRefreshScrcpy()}
                >
                  状態を再確認
                </button>
                {scrcpyStatus.running ? (
                  <button
                    className="btn btn-danger"
                    type="button"
                    disabled={scrcpyBusy}
                    onClick={() => void handleStopScrcpy()}
                  >
                    画面ミラーを停止
                  </button>
                ) : (
                  <button
                    className="btn btn-primary"
                    type="button"
                    disabled={scrcpyBusy || !scrcpyStatus.installed}
                    onClick={() => void handleLaunchScrcpy()}
                  >
                    {scrcpyBusy ? '起動中...' : 'スマホ画面ミラーリングを起動'}
                  </button>
                )}
                {scrcpyStatus.cursorRunning ? (
                  <button
                    className="btn btn-danger"
                    type="button"
                    disabled={scrcpyBusy}
                    onClick={() => void handleStopScrcpyCursor()}
                  >
                    UHID カーソルを停止
                  </button>
                ) : (
                  <button
                    className="btn"
                    type="button"
                    disabled={scrcpyBusy || !scrcpyStatus.installed}
                    onClick={() => void handleLaunchScrcpyCursor()}
                  >
                    シームレスカーソルのみ起動（映像なし）
                  </button>
                )}
              </div>
            </div>

            <div className="setting-row">
              <div>
                <div style={{ fontWeight: 600 }}>scrcpy 実行ファイル</div>
                <div className="mono muted" style={{ marginTop: 4 }}>
                  {scrcpyStatus.executablePath ?? '未検出'}
                </div>
              </div>
              <span className="pill">
                <span className={`pill-dot ${scrcpyStatus.installed ? 'ok' : 'err'}`} />
                {scrcpyStatus.installed ? '導入済み' : '未導入'}
              </span>
            </div>

            <div className="setting-row">
              <div>
                <div style={{ fontWeight: 600 }}>ADB 接続状況</div>
                <div className="mono muted" style={{ marginTop: 4 }}>
                  {scrcpyStatus.adbDevices.length > 0
                    ? `接続端末: ${scrcpyStatus.adbDevices.join(', ')}`
                    : scrcpyStatus.adbAvailable
                      ? 'ADB オンライン端末なし（下からワイヤレス接続してください）'
                      : 'adb コマンド未検出'}
                </div>
              </div>
              <span className="pill">
                <span
                  className={`pill-dot ${
                    scrcpyStatus.adbDevices.length > 0
                      ? 'ok'
                      : scrcpyStatus.adbAvailable
                        ? 'warn'
                        : 'err'
                  }`}
                />
                {scrcpyStatus.adbDevices.length > 0
                  ? `${scrcpyStatus.adbDevices.length} 台接続`
                  : '未接続'}
              </span>
            </div>

            {scrcpyStatus.lastError && (
              <div
                className="pill"
                style={{
                  marginTop: 12,
                  borderRadius: 8,
                  borderColor: 'var(--err)',
                  color: '#fca5a5',
                  width: '100%'
                }}
              >
                {scrcpyStatus.lastError}
              </div>
            )}

            {scrcpyStatus.guideMessage && (
              <div
                style={{
                  marginTop: 14,
                  padding: 12,
                  borderRadius: 8,
                  background: 'var(--bg)',
                  border: '1px solid var(--border)',
                  fontSize: 13,
                  lineHeight: 1.6
                }}
              >
                <div style={{ fontWeight: 600, marginBottom: 4 }}>接続ガイド（PayPay 完全両立）</div>
                <div className="muted">{scrcpyStatus.guideMessage}</div>
              </div>
            )}
          </div>

          <div className="card">
            <h3 className="card-title" style={{ marginBottom: 6 }}>
              ワイヤレス ADB 接続（ケーブル不要）
            </h3>
            <div className="muted" style={{ marginBottom: 10 }}>
              Xperia の「設定 → システム → 開発者向けオプション → ワイヤレスデバッグ」で表示される「IP アドレスとポート」を入力して接続します。
            </div>

            <div className="row" style={{ gap: 8, flexWrap: 'wrap' }}>
              <input
                className="input mono"
                style={{ flex: 1, minWidth: 220 }}
                placeholder="例: 192.168.11.20:38451 または 192.168.11.20:5555"
                value={adbAddressInput}
                onChange={(e) => setAdbAddressInput(e.target.value)}
              />
              {(state.connection.activeHost || state.pairedDevice?.lastLanIp) && (
                <button
                  className="btn"
                  type="button"
                  onClick={() => {
                    const ip = state.connection.activeHost ?? state.pairedDevice?.lastLanIp ?? '';
                    if (ip) setAdbAddressInput(`${ip}:5555`);
                  }}
                >
                  Xperia IP (:5555) を入力
                </button>
              )}
              <button
                className="btn btn-primary"
                type="button"
                disabled={scrcpyBusy || !adbAddressInput.trim()}
                onClick={() => void handleAdbConnect()}
              >
                接続
              </button>
              <button
                className="btn"
                type="button"
                disabled={scrcpyBusy}
                onClick={() => void handleAdbDisconnect()}
              >
                切断
              </button>
            </div>

            <div className="row" style={{ gap: 8, marginTop: 10, flexWrap: 'wrap' }}>
              <button
                className="btn"
                type="button"
                disabled={scrcpyBusy || scrcpyStatus.adbDevices.length === 0}
                onClick={() => void handleAdbEnableTcpip()}
              >
                USB → Wi-Fi (ポート5555) 固定化
              </button>
              <button
                className="btn"
                type="button"
                onClick={() => setShowAdbPairForm((prev) => !prev)}
              >
                {showAdbPairForm ? '初回ペアリング欄を閉じる' : '初回のみ: 6桁コードでペアリングする'}
              </button>
            </div>

            {showAdbPairForm && (
              <form
                onSubmit={(e) => void handleAdbPair(e)}
                style={{
                  marginTop: 12,
                  padding: 12,
                  borderRadius: 8,
                  background: 'var(--bg)',
                  border: '1px solid var(--border)',
                  display: 'flex',
                  flexDirection: 'column',
                  gap: 8
                }}
              >
                <div className="muted">
                  Android の「ワイヤレスデバッグ → ペアリングコードによるデバイスのペア設定」に表示された「IP:ポート」と「6桁の Wi-Fi ペアリングコード」を入力してください（1 回ペアリングすれば以降は上の「接続」だけで繋がります）。
                </div>
                <div className="row" style={{ gap: 8, flexWrap: 'wrap' }}>
                  <input
                    className="input mono"
                    style={{ flex: 1, minWidth: 190 }}
                    placeholder="ペアリング用 IP:ポート（例: 192.168.11.20:41234）"
                    value={adbPairAddrInput}
                    onChange={(e) => setAdbPairAddrInput(e.target.value)}
                  />
                  <input
                    className="input mono"
                    style={{ width: 160 }}
                    placeholder="6桁コード"
                    value={adbPairCodeInput}
                    onChange={(e) => setAdbPairCodeInput(e.target.value)}
                  />
                  <button
                    className="btn btn-primary"
                    type="submit"
                    disabled={scrcpyBusy || !adbPairAddrInput.trim() || !adbPairCodeInput.trim()}
                  >
                    ペアリング実行
                  </button>
                </div>
              </form>
            )}
          </div>
        </div>
      )}
    </div>
  );
};
