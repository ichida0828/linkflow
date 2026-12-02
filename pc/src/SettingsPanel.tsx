import React, { useEffect, useState } from 'react';
import type { SeamlessCursorSide, SeamlessCursorTriggerMode } from '../electron/protocol';
import type {
  AppSettings,
  ConnectionDiagnosticsResult,
  MeteredSyncMode,
  SeamlessCursorBackend,
  SeamlessCursorStatus
} from '../electron/types';

interface SettingsPanelProps {
  settings: AppSettings;
  seamlessCursor?: SeamlessCursorStatus;
  onUpdated: (next: AppSettings) => void;
}

const HOTKEY_PRESETS = [
  'CommandOrControl+Shift+S',
  'CommandOrControl+Alt+S',
  'CommandOrControl+Shift+L',
  'Alt+Shift+S'
];

export const SettingsPanel: React.FC<SettingsPanelProps> = ({
  settings,
  seamlessCursor,
  onUpdated
}) => {
  const [tailscaleInput, setTailscaleInput] = useState(settings.manualTailscaleIp);
  const [hotkeyInput, setHotkeyInput] = useState(settings.hotkey);
  const [seamlessHotkeyInput, setSeamlessHotkeyInput] = useState(settings.seamlessCursorHotkey);
  const [scrcpyPathInput, setScrcpyPathInput] = useState(settings.scrcpyPath);
  const [savedToast, setSavedToast] = useState<string | null>(null);
  const [cursorStatusText, setCursorStatusText] = useState<string | null>(null);
  const [diagRunning, setDiagRunning] = useState(false);
  const [diagResult, setDiagResult] = useState<ConnectionDiagnosticsResult | null>(null);

  useEffect(() => {
    setTailscaleInput(settings.manualTailscaleIp);
    setHotkeyInput(settings.hotkey);
    setSeamlessHotkeyInput(settings.seamlessCursorHotkey);
    setScrcpyPathInput(settings.scrcpyPath);
  }, [
    settings.manualTailscaleIp,
    settings.hotkey,
    settings.seamlessCursorHotkey,
    settings.scrcpyPath
  ]);

  const handleToggleSeamlessCursorTest = async () => {
    try {
      const nextStatus = await window.linkflow.toggleSeamlessCursor();
      setCursorStatusText(
        nextStatus.active
          ? 'シームレスカーソル: 操作中（Esc で解除）'
          : 'シームレスカーソル: 待機中'
      );
    } catch (err) {
      setCursorStatusText(err instanceof Error ? err.message : String(err));
    }
  };

  const handleRunDiagnostics = async () => {
    setDiagRunning(true);
    try {
      const res = await window.linkflow.runConnectionDiagnostics();
      setDiagResult(res);
    } finally {
      setDiagRunning(false);
    }
  };

  const patch = async (partial: Partial<AppSettings>, message = '設定を保存しました') => {
    const next = await window.linkflow.updateSettings(partial);
    onUpdated(next);
    setSavedToast(message);
    setTimeout(() => setSavedToast(null), 2000);
  };

  const handleBrowseFolder = async (kind: 'photos' | 'downloads') => {
    const chosen = await window.linkflow.pickFolder(kind);
    if (!chosen) return;
    await patch(kind === 'photos' ? { photosDir: chosen } : { downloadsDir: chosen });
  };

  return (
    <div className="card">
      <div className="row" style={{ justifyContent: 'space-between', marginBottom: 8 }}>
        <h2 className="card-title" style={{ margin: 0 }}>設定</h2>
        {savedToast && <span className="pill">{savedToast}</span>}
      </div>

      <div className="setting-row">
        <div style={{ flex: 1 }}>
          <div style={{ fontWeight: 600 }}>写真の保存先フォルダ</div>
          <div className="mono muted" style={{ marginTop: 4 }}>{settings.photosDir}</div>
        </div>
        <button className="btn" onClick={() => void handleBrowseFolder('photos')}>
          変更...
        </button>
      </div>

      <div className="setting-row">
        <div style={{ flex: 1 }}>
          <div style={{ fontWeight: 600 }}>その他ファイルの保存先フォルダ</div>
          <div className="mono muted" style={{ marginTop: 4 }}>{settings.downloadsDir}</div>
        </div>
        <button className="btn" onClick={() => void handleBrowseFolder('downloads')}>
          変更...
        </button>
      </div>

      <div className="setting-row">
        <div>
          <div style={{ fontWeight: 600 }}>写真受信時の PC クリップボード自動コピー</div>
          <div className="muted">スマホから写真を受信したら即座に貼り付け可能にします（既定 ON）</div>
        </div>
        <input
          type="checkbox"
          checked={settings.autoCopyReceivedImages}
          onChange={(e) => void patch({ autoCopyReceivedImages: e.target.checked })}
        />
      </div>

      <div className="setting-row">
        <div>
          <div style={{ fontWeight: 600 }}>Windows 起動時自動起動</div>
          <div className="muted">サインイン時に自動で LinkFlow をトレイに常駐させます（既定 ON）</div>
        </div>
        <input
          type="checkbox"
          checked={settings.openAtLogin}
          onChange={(e) => void patch({ openAtLogin: e.target.checked })}
        />
      </div>

      <div className="setting-row" style={{ alignItems: 'flex-start', flexDirection: 'column' }}>
        <div className="row" style={{ width: '100%', justifyContent: 'space-between' }}>
          <div>
            <div style={{ fontWeight: 600 }}>画面端ドロップゾーン</div>
            <div className="muted">
              画面端に薄いハンドルを常駐させ、ドラッグ時に展開します（既定 ON・右端・上下50%・長さ180px）
            </div>
          </div>
          <div className="row">
            <select
              className="select"
              style={{ width: 110 }}
              value={settings.edgeDropSide}
              disabled={!settings.edgeDropEnabled}
              onChange={(e) =>
                void patch({ edgeDropSide: e.target.value === 'left' ? 'left' : 'right' })
              }
            >
              <option value="right">右端</option>
              <option value="left">左端</option>
            </select>
            <input
              type="checkbox"
              checked={settings.edgeDropEnabled}
              onChange={(e) => void patch({ edgeDropEnabled: e.target.checked })}
            />
          </div>
        </div>
        <div
          style={{
            width: '100%',
            display: 'grid',
            gridTemplateColumns: '1fr 1fr',
            gap: 12,
            marginTop: 8
          }}
        >
          <label style={{ display: 'flex', flexDirection: 'column', gap: 4 }}>
            <span className="muted" style={{ fontSize: 12 }}>
              上下の位置（上端 0% 〜 下端 100%）: <strong>{settings.edgeDropVerticalPos}%</strong>
            </span>
            <input
              type="range"
              min={0}
              max={100}
              step={1}
              disabled={!settings.edgeDropEnabled}
              value={settings.edgeDropVerticalPos}
              onChange={(e) => {
                const val = Number(e.target.value);
                void window.linkflow.updateSettings({ edgeDropVerticalPos: val }).then(onUpdated);
              }}
            />
          </label>
          <label style={{ display: 'flex', flexDirection: 'column', gap: 4 }}>
            <span className="muted" style={{ fontSize: 12 }}>
              バーの長さ（縦幅）: <strong>{settings.edgeDropHeight}px</strong>
            </span>
            <input
              type="range"
              min={80}
              max={400}
              step={10}
              disabled={!settings.edgeDropEnabled}
              value={settings.edgeDropHeight}
              onChange={(e) => {
                const val = Number(e.target.value);
                void window.linkflow.updateSettings({ edgeDropHeight: val }).then(onUpdated);
              }}
            />
          </label>
        </div>
      </div>

      <div className="setting-row" style={{ alignItems: 'flex-start', flexDirection: 'column' }}>
        <div className="row" style={{ width: '100%', justifyContent: 'space-between' }}>
          <div>
            <div style={{ fontWeight: 600 }}>クイック送信ホットキー</div>
            <div className="muted">
              クリップボードの画像・URL・テキストをスマホへ即送信します（既定 CommandOrControl+Shift+S）
            </div>
          </div>
          <input
            type="checkbox"
            checked={settings.hotkeyEnabled}
            onChange={(e) => void patch({ hotkeyEnabled: e.target.checked })}
          />
        </div>
        <div className="row" style={{ width: '100%', marginTop: 6 }}>
          <input
            className="input mono"
            disabled={!settings.hotkeyEnabled}
            value={hotkeyInput}
            placeholder="CommandOrControl+Shift+S"
            onChange={(e) => setHotkeyInput(e.target.value)}
          />
          <select
            className="select"
            style={{ width: 220 }}
            disabled={!settings.hotkeyEnabled}
            value={HOTKEY_PRESETS.includes(hotkeyInput) ? hotkeyInput : ''}
            onChange={(e) => {
              if (e.target.value) {
                setHotkeyInput(e.target.value);
                void patch({ hotkey: e.target.value });
              }
            }}
          >
            <option value="">プリセットを選択...</option>
            {HOTKEY_PRESETS.map((preset) => (
              <option key={preset} value={preset}>
                {preset}
              </option>
            ))}
          </select>
          <button
            className="btn"
            disabled={!settings.hotkeyEnabled || !hotkeyInput.trim()}
            onClick={() => void patch({ hotkey: hotkeyInput.trim() })}
          >
            適用
          </button>
        </div>
      </div>

      <div className="setting-row">
        <div style={{ flex: 1 }}>
          <div style={{ fontWeight: 600 }}>モバイル回線（5G＋Tailscale）時の同期モード</div>
          <div className="muted">従量課金回線接続時の写真トレイ同期ポリシーを選択します</div>
        </div>
        <select
          className="select"
          style={{ width: 250 }}
          value={settings.meteredSyncMode}
          onChange={(e) =>
            void patch({ meteredSyncMode: e.target.value as MeteredSyncMode })
          }
        >
          <option value="thumbnail_only">サムネイルのみ自動同期（既定）</option>
          <option value="full_sync">通常通り自動同期</option>
          <option value="manual_only">自動同期オフ（手動のみ）</option>
        </select>
      </div>

      <div className="setting-row">
        <div>
          <div style={{ fontWeight: 600 }}>ADB サイレント APK 導入</div>
          <div className="muted">
            USB/ワイヤレス ADB 接続中の端末があれば `.apk` 送信時に `adb install -r` を自動実行します
          </div>
        </div>
        <input
          type="checkbox"
          checked={settings.adbSilentInstall}
          onChange={(e) => void patch({ adbSilentInstall: e.target.checked })}
        />
      </div>

      <div className="setting-row">
        <div>
          <div style={{ fontWeight: 600 }}>ユニバーサルクリップボード同期</div>
          <div className="muted">
            PC とスマホ間でテキスト・画像クリップボードを自動同期します（既定 ON）
          </div>
        </div>
        <input
          type="checkbox"
          checked={settings.clipboardSyncEnabled}
          onChange={(e) => void patch({ clipboardSyncEnabled: e.target.checked })}
        />
      </div>

      <div className="setting-row">
        <div>
          <div style={{ fontWeight: 600 }}>スマホ通知ミラーリング</div>
          <div className="muted">
            Android に届いた通知を PC 上に通知・一覧表示します（既定 ON）
          </div>
        </div>
        <input
          type="checkbox"
          checked={settings.notificationMirrorEnabled}
          onChange={(e) => void patch({ notificationMirrorEnabled: e.target.checked })}
        />
      </div>

      <div className="setting-row">
        <div>
          <div style={{ fontWeight: 600 }}>プライバシーモード</div>
          <div className="muted">
            有効時は通知本文・認証コードを画面・トースト上で隠します（既定 OFF）
          </div>
        </div>
        <input
          type="checkbox"
          checked={settings.privacyMode}
          onChange={(e) => void patch({ privacyMode: e.target.checked })}
        />
      </div>

      <div className="setting-row">
        <div>
          <div style={{ fontWeight: 600 }}>認証コード (OTP) 自動コピー</div>
          <div className="muted">
            スマホ通知から認証コードを検出した際に PC クリップボードへ自動コピーします（既定 ON）
          </div>
        </div>
        <input
          type="checkbox"
          checked={settings.autoCopyOtp}
          onChange={(e) => void patch({ autoCopyOtp: e.target.checked })}
        />
      </div>

      <div className="setting-row">
        <div>
          <div style={{ fontWeight: 600 }}>スマホ低バッテリー通知</div>
          <div className="muted">
            非充電時にスマホ電池が 20% 以下になったとき PC へ通知します（既定 ON）
          </div>
        </div>
        <input
          type="checkbox"
          checked={settings.lowBatteryNotifyEnabled}
          onChange={(e) => void patch({ lowBatteryNotifyEnabled: e.target.checked })}
        />
      </div>

      <div className="setting-row">
        <div>
          <div style={{ fontWeight: 600 }}>リモート電源操作の許可（ロック／スリープ）</div>
          <div className="muted">
            スマホのリモコンから PC のロック・スリープ操作を受け付けます（既定 ON）
          </div>
        </div>
        <input
          type="checkbox"
          checked={settings.allowRemotePowerControl}
          onChange={(e) => void patch({ allowRemotePowerControl: e.target.checked })}
        />
      </div>

      <div className="setting-row" style={{ alignItems: 'flex-start', flexDirection: 'column' }}>
        <div className="row" style={{ width: '100%', justifyContent: 'space-between' }}>
          <div>
            <div style={{ fontWeight: 600 }}>scrcpy（高画質スマホ操作モード）設定</div>
            <div className="muted">
              空白時は PATH または `pc/bin/scrcpy/scrcpy.exe` を自動検出します
            </div>
          </div>
          <label className="row" style={{ gap: 6 }}>
            <span className="muted">音声転送</span>
            <input
              type="checkbox"
              checked={settings.scrcpyAudioEnabled}
              onChange={(e) => void patch({ scrcpyAudioEnabled: e.target.checked })}
            />
          </label>
        </div>
        <div className="row" style={{ width: '100%', marginTop: 6 }}>
          <input
            className="input mono"
            placeholder="任意: C:\tools\scrcpy\scrcpy.exe"
            value={scrcpyPathInput}
            onChange={(e) => setScrcpyPathInput(e.target.value)}
          />
          <button
            className="btn"
            onClick={() => void patch({ scrcpyPath: scrcpyPathInput.trim() })}
          >
            保存
          </button>
        </div>
      </div>

      <div className="setting-row" style={{ alignItems: 'flex-start', flexDirection: 'column' }}>
        <div className="row" style={{ width: '100%', justifyContent: 'space-between' }}>
          <div>
            <div style={{ fontWeight: 600 }}>シームレスカーソル（PC → Xperia 操作）</div>
            <div className="muted">
              PC のマウス・キーボードをそのまま Xperia の仮想カーソルとして操作します（Esc で解除）
            </div>
          </div>
          <div className="row">
            <span className="pill">
              <span className={`pill-dot ${seamlessCursor?.active ? 'ok' : ''}`} />
              {seamlessCursor?.active ? '操作中' : '待機中'}
            </span>
            <input
              type="checkbox"
              checked={settings.seamlessCursorEnabled}
              onChange={(e) => void patch({ seamlessCursorEnabled: e.target.checked })}
            />
          </div>
        </div>

        <div
          style={{
            width: '100%',
            display: 'grid',
            gridTemplateColumns: '1fr 1fr 140px',
            gap: 10,
            marginTop: 8
          }}
        >
          <label style={{ display: 'flex', flexDirection: 'column', gap: 4 }}>
            <span className="muted" style={{ fontSize: 12 }}>操作方式</span>
            <select
              className="select"
              disabled={!settings.seamlessCursorEnabled}
              value={settings.seamlessCursorBackend}
              onChange={(e) =>
                void patch({
                  seamlessCursorBackend: (e.target.value === 'accessibility'
                    ? 'accessibility'
                    : 'scrcpy_uhid') as SeamlessCursorBackend
                })
              }
            >
              <option value="scrcpy_uhid">ワイヤレス ADB / scrcpy（PayPay両立・推奨）</option>
              <option value="accessibility">ユーザー補助（PayPay 等で制限あり）</option>
            </select>
          </label>

          <label style={{ display: 'flex', flexDirection: 'column', gap: 4 }}>
            <span className="muted" style={{ fontSize: 12 }}>発動方式</span>
            <select
              className="select"
              disabled={!settings.seamlessCursorEnabled}
              value={settings.seamlessCursorTriggerMode}
              onChange={(e) =>
                void patch({
                  seamlessCursorTriggerMode: e.target.value as SeamlessCursorTriggerMode
                })
              }
            >
              <option value="hotkey_only">ホットキーのみ（既定）</option>
              <option value="edge_dwell">画面端で 400ms 滞在して発動</option>
              <option value="edge_instant">画面端に到達したら即発動</option>
            </select>
          </label>

          <label style={{ display: 'flex', flexDirection: 'column', gap: 4 }}>
            <span className="muted" style={{ fontSize: 12 }}>画面端の方向</span>
            <select
              className="select"
              disabled={!settings.seamlessCursorEnabled}
              value={settings.seamlessCursorSide}
              onChange={(e) =>
                void patch({
                  seamlessCursorSide: (e.target.value === 'left'
                    ? 'left'
                    : 'right') as SeamlessCursorSide
                })
              }
            >
              <option value="right">右端</option>
              <option value="left">左端</option>
            </select>
          </label>
        </div>

        <div className="row" style={{ width: '100%', marginTop: 8 }}>
          <input
            className="input mono"
            disabled={!settings.seamlessCursorEnabled}
            value={seamlessHotkeyInput}
            placeholder="CommandOrControl+Alt+Right"
            onChange={(e) => setSeamlessHotkeyInput(e.target.value)}
          />
          <button
            className="btn"
            disabled={!settings.seamlessCursorEnabled || !seamlessHotkeyInput.trim()}
            onClick={() => void patch({ seamlessCursorHotkey: seamlessHotkeyInput.trim() })}
          >
            適用
          </button>
          <button
            className="btn btn-primary"
            disabled={!settings.seamlessCursorEnabled}
            onClick={() => void handleToggleSeamlessCursorTest()}
          >
            今すぐ切替
          </button>
        </div>
        {cursorStatusText && (
          <div className="muted" style={{ marginTop: 6 }}>{cursorStatusText}</div>
        )}
      </div>

      <div className="setting-row" style={{ alignItems: 'flex-start', flexDirection: 'column' }}>
        <div>
          <div style={{ fontWeight: 600 }}>Tailscale IP 手動設定（任意）</div>
          <div className="muted">
            自動検出（100.64.0.0/10）に加えて手動でスマホまたは PC の Tailscale IP を補助指定します
          </div>
        </div>
        <div className="row" style={{ width: '100%' }}>
          <input
            className="input mono"
            placeholder="例: 100.64.0.12"
            value={tailscaleInput}
            onChange={(e) => setTailscaleInput(e.target.value)}
          />
          <button
            className="btn"
            onClick={() => void patch({ manualTailscaleIp: tailscaleInput.trim() })}
          >
            保存
          </button>
        </div>
      </div>

      <div className="setting-row" style={{ alignItems: 'flex-start', flexDirection: 'column' }}>
        <div className="row" style={{ width: '100%', justifyContent: 'space-between' }}>
          <div>
            <div style={{ fontWeight: 600 }}>ネットワーク接続診断</div>
            <div className="muted">
              LAN IP・テザリングゲートウェイ・Tailscale・PC 待機ポート・Android 到達性を一括チェックします
            </div>
          </div>
          <button
            className="btn btn-primary"
            disabled={diagRunning}
            onClick={() => void handleRunDiagnostics()}
          >
            {diagRunning ? '診断中...' : '接続診断を実行'}
          </button>
        </div>

        {diagResult && (
          <div style={{ width: '100%', marginTop: 10 }}>
            <div className="pill" style={{ borderRadius: 8, marginBottom: 10 }}>
              {diagResult.summary}（{new Date(diagResult.testedAt).toLocaleTimeString('ja-JP')}）
            </div>
            <div className="history-list">
              {diagResult.checks.map((item) => (
                <div key={item.name} className="history-item">
                  <div style={{ minWidth: 0, flex: 1 }}>
                    <div style={{ fontWeight: 600 }}>{item.name}</div>
                    <div className="muted" style={{ marginTop: 3 }}>{item.detail}</div>
                  </div>
                  <span
                    className="pill"
                    style={{
                      borderColor: item.ok ? 'var(--ok)' : 'var(--err)',
                      color: item.ok ? '#86efac' : '#fca5a5'
                    }}
                  >
                    {item.ok ? 'OK' : 'NG'}
                  </span>
                </div>
              ))}
            </div>
          </div>
        )}
      </div>
    </div>
  );
};
