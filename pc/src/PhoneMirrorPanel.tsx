import React, { useEffect, useState } from 'react';
import type { SeamlessCursorSide, SeamlessCursorTriggerMode } from '../electron/protocol';
import type { LinkFlowStateSnapshot, ScrcpyStatus } from '../electron/types';

interface PhoneMirrorPanelProps {
  state: LinkFlowStateSnapshot;
}

export const PhoneMirrorPanel: React.FC<PhoneMirrorPanelProps> = ({ state }) => {
  const [feedback, setFeedback] = useState<string | null>(null);
  const [scrcpyStatus, setScrcpyStatus] = useState<ScrcpyStatus>(state.scrcpyStatus);
  const [scrcpyBusy, setScrcpyBusy] = useState(false);
  const [adbAddressInput, setAdbAddressInput] = useState(state.settings.wirelessAdbAddress || '');
  const [showAdbPairForm, setShowAdbPairForm] = useState(false);
  const [adbPairAddrInput, setAdbPairAddrInput] = useState('');
  const [adbPairCodeInput, setAdbPairCodeInput] = useState('');

  useEffect(() => {
    setScrcpyStatus(state.scrcpyStatus);
  }, [state.scrcpyStatus]);

  useEffect(() => {
    if (state.settings.wirelessAdbAddress) {
      setAdbAddressInput(state.settings.wirelessAdbAddress);
    }
  }, [state.settings.wirelessAdbAddress]);

  useEffect(() => {
    void window.linkflow
      .getScrcpyStatus()
      .then((status) => setScrcpyStatus(status))
      .catch(() => undefined);
  }, []);

  const showToast = (msg: string) => {
    setFeedback(msg);
    setTimeout(() => {
      setFeedback((prev) => (prev === msg ? null : prev));
    }, 3500);
  };

  const handleLaunchScrcpy = async () => {
    setScrcpyBusy(true);
    try {
      const next = await window.linkflow.launchScrcpy();
      setScrcpyStatus(next);
      showToast('scrcpy 画面ミラーリングを起動しました');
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
      showToast('scrcpy 画面ミラーリングを終了しました');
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

  const handleStartSeamlessStandby = async () => {
    setScrcpyBusy(true);
    try {
      const next = await window.linkflow.launchScrcpyCursor();
      setScrcpyStatus(next);
      const sideLabel = state.settings.seamlessCursorSide === 'left' ? '左端' : '右端';
      showToast(
        `画面端シームレスカーソル待機を開始しました（PC 画面の${sideLabel}を越えると Xperia へ移動します）`
      );
    } catch (err) {
      showToast(err instanceof Error ? err.message : String(err));
      const refreshed = await window.linkflow.getScrcpyStatus().catch(() => null);
      if (refreshed) setScrcpyStatus(refreshed);
    } finally {
      setScrcpyBusy(false);
    }
  };

  const handleStopSeamlessStandby = async () => {
    setScrcpyBusy(true);
    try {
      const next = await window.linkflow.stopScrcpyCursor();
      setScrcpyStatus(next);
      showToast('シームレスカーソル待機を停止しました');
    } catch (err) {
      showToast(err instanceof Error ? err.message : String(err));
    } finally {
      setScrcpyBusy(false);
    }
  };

  const handleEnterCursorNow = async () => {
    try {
      await window.linkflow.toggleSeamlessCursor();
    } catch (err) {
      showToast(err instanceof Error ? err.message : String(err));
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

  const cursor = state.seamlessCursor;
  const sideLabel = cursor.side === 'left' ? '左端' : '右端';
  const returnEdgeLabel = cursor.side === 'left' ? '右端' : '左端';

  const statusPillText = cursor.active
    ? 'Xperia 操作中（反対端または Esc で復帰）'
    : cursor.standby
      ? cursor.triggerMode === 'hotkey_only'
        ? `待機中（ホットキーのみ設定のため画面端無効・${cursor.hotkey}）`
        : cursor.triggerMode === 'edge_dwell'
          ? `待機中（PC ${sideLabel} 400ms 滞在で自動移動）`
          : `待機中（PC ${sideLabel}を越えると自動移動）`
      : scrcpyStatus.running
        ? 'scrcpy 画面ミラー中'
        : '待機停止中';

  const handleUpdateCursorSetting = async (partial: {
    seamlessCursorTriggerMode?: SeamlessCursorTriggerMode;
    seamlessCursorSide?: SeamlessCursorSide;
  }) => {
    try {
      await window.linkflow.updateSettings(partial);
      showToast('シームレスカーソル設定を反映しました');
    } catch (err) {
      showToast(err instanceof Error ? err.message : String(err));
    }
  };

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
      <div className="card">
        <div
          className="row"
          style={{ justifyContent: 'space-between', flexWrap: 'wrap', marginBottom: 14, gap: 10 }}
        >
          <div>
            <h2 className="card-title" style={{ margin: 0 }}>
              スマホ操作・シームレスカーソル（PayPay 完全両立）
            </h2>
            <div className="muted" style={{ marginTop: 4 }}>
              ユーザー補助を使わず、ワイヤレス ADB + Headless UHID で画面端シームレス移動と 60fps 画面ミラーを実行します
            </div>
          </div>

          <span className="pill">
            <span
              className={`pill-dot ${
                cursor.active || cursor.standby || scrcpyStatus.running ? 'ok' : ''
              }`}
            />
            {statusPillText}
          </span>
        </div>

        <div className="row" style={{ gap: 8, flexWrap: 'wrap', marginBottom: 14 }}>
          {cursor.standby ? (
            <>
              <button
                className="btn btn-danger"
                type="button"
                disabled={scrcpyBusy}
                onClick={() => void handleStopSeamlessStandby()}
              >
                {`シームレスカーソル待機を停止（${cursor.hotkey}）`}
              </button>
              <button
                className="btn"
                type="button"
                disabled={scrcpyBusy}
                onClick={() => void handleEnterCursorNow()}
              >
                {cursor.active ? 'PC に戻す' : '今すぐ Xperia へカーソル移動'}
              </button>
            </>
          ) : (
            <button
              className="btn btn-primary"
              type="button"
              disabled={scrcpyBusy || !scrcpyStatus.installed}
              onClick={() => void handleStartSeamlessStandby()}
            >
              {scrcpyBusy ? '準備中...' : `シームレスカーソル待機を開始（${cursor.hotkey}）`}
            </button>
          )}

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
              className="btn"
              type="button"
              disabled={scrcpyBusy || !scrcpyStatus.installed}
              onClick={() => void handleLaunchScrcpy()}
            >
              スマホ画面ミラーリングを起動（60fps）
            </button>
          )}

          <button
            className="btn"
            type="button"
            disabled={scrcpyBusy}
            onClick={() => void handleRefreshScrcpy()}
          >
            状態を再確認
          </button>
        </div>

        <div
          style={{
            marginBottom: 14,
            padding: 12,
            borderRadius: 8,
            background: 'var(--bg)',
            border: '1px solid var(--border)',
            fontSize: 13,
            lineHeight: 1.6
          }}
        >
          <div
            className="row"
            style={{ justifyContent: 'space-between', flexWrap: 'wrap', gap: 10, marginBottom: 8 }}
          >
            <div style={{ fontWeight: 600 }}>シームレスカーソルの動作設定・使い方</div>
            <div className="row" style={{ gap: 8, flexWrap: 'wrap' }}>
              <select
                className="select"
                style={{ width: 220 }}
                value={state.settings.seamlessCursorTriggerMode}
                onChange={(e) =>
                  void handleUpdateCursorSetting({
                    seamlessCursorTriggerMode: e.target.value as SeamlessCursorTriggerMode
                  })
                }
              >
                <option value="edge_instant">画面端を越えたら即移動（推奨）</option>
                <option value="edge_dwell">画面端で 400ms 滞在して移動</option>
                <option value="hotkey_only">ホットキーのみ（画面端無効）</option>
              </select>
              <select
                className="select"
                style={{ width: 100 }}
                value={state.settings.seamlessCursorSide}
                onChange={(e) =>
                  void handleUpdateCursorSetting({
                    seamlessCursorSide: e.target.value === 'left' ? 'left' : 'right'
                  })
                }
              >
                <option value="right">右端</option>
                <option value="left">左端</option>
              </select>
            </div>
          </div>
          <div className="muted">
            {cursor.triggerMode === 'hotkey_only' ? (
              <>
                現在は <strong>「ホットキーのみ（{cursor.hotkey}）」</strong> のため、画面端へ動かしても移動しません。端で自動移動するには上の選択を「画面端を越えたら即移動」にしてください。
              </>
            ) : (
              <>
                待機中に PC マウスを画面の <strong>{sideLabel}</strong> へそのまま動かすと Xperia 上へカーソルが移り、クリック・右クリック（戻る）・スクロール・文字入力ができます。
                Xperia の <strong>{returnEdgeLabel}</strong> へ戻すか、<strong>Esc</strong>（または <strong>{cursor.hotkey}</strong>）を押すと PC の同じ高さへ復帰します。
                PC 操作中に <strong>{cursor.hotkey}</strong> を押すと待機の開始／停止を切り替えられます（ファイルをドラッグ中のエッジドロップとは自動で干渉しません）。
              </>
            )}
          </div>
        </div>

        <div className="setting-row">
          <div>
            <div style={{ fontWeight: 600 }}>scrcpy / scrcpy-server</div>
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

        {(scrcpyStatus.lastError || cursor.lastError) && (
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
            {cursor.lastError ?? scrcpyStatus.lastError}
          </div>
        )}

        {feedback && (
          <div className="pill" style={{ marginTop: 12, borderRadius: 8 }}>
            {feedback}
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
            <div style={{ fontWeight: 600, marginBottom: 4 }}>ワイヤレス ADB 接続ガイド</div>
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

        <div className="row" style={{ gap: 8, flexWrap: 'wrap', marginTop: 10 }}>
          <button
            className="btn"
            type="button"
            onClick={() => setShowAdbPairForm((v) => !v)}
          >
            {showAdbPairForm ? 'ペアリング入力を閉じる' : '初回のみ: 6桁コードでペアリングする'}
          </button>
          <button
            className="btn"
            type="button"
            disabled={scrcpyBusy}
            onClick={() => void handleAdbEnableTcpip()}
          >
            USB → Wi-Fi (ポート5555) 固定化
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
            <div className="muted" style={{ fontSize: 12 }}>
              Xperia のワイヤレスデバッグ画面で「ペアリングコードによるデバイスのペア設定」をタップして表示される IP:ポート と 6桁コードを入力してください。
            </div>
            <div className="row" style={{ gap: 8, flexWrap: 'wrap' }}>
              <input
                className="input mono"
                style={{ flex: 2, minWidth: 180 }}
                placeholder="ペアリング用 IP:ポート (例: 192.168.11.20:41234)"
                value={adbPairAddrInput}
                onChange={(e) => setAdbPairAddrInput(e.target.value)}
              />
              <input
                className="input mono"
                style={{ flex: 1, minWidth: 120 }}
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
  );
};
