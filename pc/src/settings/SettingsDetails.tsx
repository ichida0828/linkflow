import React, { useEffect, useState } from 'react';
import type { SeamlessCursorSide, SeamlessCursorTriggerMode } from '../../electron/protocol';
import type {
  AppSettings,
  ConnectionDiagnosticsResult,
  LinkFlowStateSnapshot,
  MeteredSyncMode
} from '../../electron/types';
import type { UpdateState } from '../../electron/updater';
import { Icon } from '../ui/Icon';
import { formatClock, formatHotkey } from '../ui/format';
import { Field, Pill } from '../ui/parts';
import { useToast } from '../ui/Toast';
import { useScrcpyStatus } from '../ui/useScrcpyStatus';
import { ActionItem, FieldItem, SegItem, SetCard, SetItem, SliderItem, ToggleItem } from './SettingsParts';

/** 設定を保存して画面に反映する関数（message を null にするとトーストを出さない） */
export type PatchFn = (partial: Partial<AppSettings>, message?: string | null) => Promise<void>;

interface DetailProps {
  state: LinkFlowStateSnapshot;
  patch: PatchFn;
}

export const HOTKEY_PRESETS = [
  'CommandOrControl+Shift+S',
  'CommandOrControl+Alt+S',
  'CommandOrControl+Shift+L',
  'Alt+Shift+S'
];

export const TRIGGER_LABELS: Record<SeamlessCursorTriggerMode, string> = {
  edge_instant: '端に触れたらすぐ',
  edge_dwell: '端で少し止まったら',
  hotkey_only: 'ホットキーのみ'
};

/* ---------- 接続の診断 ---------- */
export const DiagnosticsView: React.FC = () => {
  const [diagRunning, setDiagRunning] = useState(false);
  const [diagResult, setDiagResult] = useState<ConnectionDiagnosticsResult | null>(null);
  const { say } = useToast();

  const handleRunDiagnostics = async () => {
    setDiagRunning(true);
    try {
      setDiagResult(await window.linkflow.runConnectionDiagnostics());
    } catch (e) {
      say(e instanceof Error ? e.message : '接続診断に失敗しました', 'err');
    } finally {
      setDiagRunning(false);
    }
  };

  return (
    <div className="stack-14">
      <SetCard>
        <ActionItem
          label="接続診断"
          desc="LAN・テザリング・クラウド中継・PC の待ち受け・スマホへの到達性を、まとめて調べます。"
          buttonLabel={diagRunning ? '診断中...' : diagResult ? 'もう一度実行' : '接続診断を実行'}
          primary
          disabled={diagRunning}
          onClick={() => void handleRunDiagnostics()}
        />
      </SetCard>

      {diagResult && (
        <>
          <div className="text-13 muted" style={{ paddingLeft: 4 }} role="status">
            {diagResult.summary}（{formatClock(diagResult.testedAt)}）
          </div>
          <div className="list">
            {diagResult.checks.map((item) => (
              <div key={item.name} className="diag-row">
                <span className={`diag-badge ${item.ok ? 'ok' : 'ng'}`}>{item.ok ? 'OK' : 'NG'}</span>
                <div style={{ minWidth: 0 }}>
                  <div style={{ fontWeight: 600 }}>{item.name}</div>
                  <div className="text-13 muted">{item.detail}</div>
                </div>
              </div>
            ))}
          </div>
        </>
      )}
    </div>
  );
};

/* ---------- 中継サーバー URL（端末の「詳しい情報」に置く） ---------- */
export const RelayUrlItem: React.FC<DetailProps> = ({ state, patch }) => {
  const settings = state.settings;
  const [relayUrlInput, setRelayUrlInput] = useState(settings.relayUrl);
  const { say } = useToast();

  useEffect(() => {
    setRelayUrlInput(settings.relayUrl);
  }, [settings.relayUrl]);

  const handleSaveRelayUrl = () => {
    const trimmed = relayUrlInput.trim();
    if (trimmed && !/^https?:\/\/\S+$/i.test(trimmed)) {
      say('中継サーバー URL は http:// または https:// から始まる形式で入力してください', 'warn');
      return;
    }
    void patch({ relayUrl: trimmed });
  };

  return (
    <FieldItem
      label="中継サーバー URL（既定設定済み・自前サーバー可）"
      desc="既定の共有中継サーバー（Cloudflare Workers・E2E 暗号化）が設定済みです。自前サーバーを使う場合のみ書き換えてください。"
      value={relayUrlInput}
      onChange={setRelayUrlInput}
      placeholder="https://linkflow-relay.linkflow.workers.dev"
      disabled={!settings.relayEnabled}
      buttonLabel="保存"
      onSubmit={handleSaveRelayUrl}
    />
  );
};

/* ---------- スマホへ送る（URL・文字） ---------- */
export const SendToPhoneDetail: React.FC<DetailProps> = ({ state }) => {
  const { say } = useToast();
  const paired = !!state.pairedDevice;
  const [urlInput, setUrlInput] = useState('');
  const [textInput, setTextInput] = useState('');
  const [busy, setBusy] = useState<'url' | 'text' | null>(null);

  const handleSendUrl = async () => {
    if (!urlInput.trim()) return;
    setBusy('url');
    try {
      const rec = await window.linkflow.sendUrl(urlInput);
      if (rec.status === 'success') {
        say('スマホのブラウザで開きました');
        setUrlInput('');
      } else {
        say(rec.detail ?? 'URL 送信に失敗しました', 'err');
      }
    } catch (err) {
      say(err instanceof Error ? err.message : 'URL 送信に失敗しました', 'err');
    } finally {
      setBusy(null);
    }
  };

  const handleSendText = async () => {
    if (!textInput.trim()) return;
    setBusy('text');
    try {
      await window.linkflow.sendClipboardText(textInput);
      setTextInput('');
      say('スマホのクリップボードへ送信しました');
    } catch (err) {
      say(err instanceof Error ? err.message : 'クリップボード送信に失敗しました', 'err');
    } finally {
      setBusy(null);
    }
  };

  return (
    <SetCard>
      <FieldItem
        label="URL をスマホで開く"
        desc="http:// または https:// の URL を、スマホのブラウザで開きます。"
        value={urlInput}
        onChange={setUrlInput}
        placeholder="https://"
        buttonLabel={busy === 'url' ? '送信中...' : 'スマホで開く'}
        primary
        disabled={!paired}
        buttonDisabled={busy !== null || !urlInput.trim()}
        onSubmit={() => void handleSendUrl()}
      />
      <FieldItem
        label="文字をスマホのクリップボードへ送る"
        desc="ここに入れた文字を、スマホのクリップボードへ入れます。"
        value={textInput}
        onChange={setTextInput}
        placeholder="スマホへ送る文字"
        buttonLabel={busy === 'text' ? '送信中...' : '送る'}
        disabled={!paired}
        buttonDisabled={busy !== null || !textInput.trim()}
        onSubmit={() => void handleSendText()}
      />
    </SetCard>
  );
};

/* ---------- 保存先フォルダ ---------- */
export const FolderDetail: React.FC<DetailProps> = ({ state, patch }) => {
  const settings = state.settings;

  const handleBrowseFolder = async (kind: 'photos' | 'downloads') => {
    const chosen = await window.linkflow.pickFolder(kind);
    if (!chosen) return;
    await patch(kind === 'photos' ? { photosDir: chosen } : { downloadsDir: chosen });
  };

  return (
    <SetCard>
      <ActionItem
        label="写真の保存先"
        buttonLabel="変更"
        onClick={() => void handleBrowseFolder('photos')}
      >
        <div className="path-box">{settings.photosDir}</div>
      </ActionItem>
      <ActionItem
        label="その他ファイルの保存先"
        buttonLabel="変更"
        onClick={() => void handleBrowseFolder('downloads')}
      >
        <div className="path-box">{settings.downloadsDir}</div>
      </ActionItem>
      <ToggleItem
        label="受け取った写真を PC のクリップボードへコピー"
        desc="スマホから写真を受け取ったら、すぐ貼り付けられるようにします。"
        checked={settings.autoCopyReceivedImages}
        onChange={(v) => void patch({ autoCopyReceivedImages: v })}
      />
    </SetCard>
  );
};

/* ---------- 従量回線 ---------- */
export const MeteredDetail: React.FC<DetailProps> = ({ state, patch }) => (
  <SetCard>
    <SegItem
      label="5G などの従量回線につながっているとき"
      desc="写真トレイの自動読み込みをどこまで行うかを選びます。"
      options={[
        { value: 'thumbnail_only' as MeteredSyncMode, label: 'サムネイルのみ（既定）' },
        { value: 'full_sync' as MeteredSyncMode, label: 'すべて同期' },
        { value: 'manual_only' as MeteredSyncMode, label: '手動のみ' }
      ]}
      value={state.settings.meteredSyncMode}
      onChange={(v) => void patch({ meteredSyncMode: v })}
    />
  </SetCard>
);

/* ---------- APK ---------- */
export const ApkDetail: React.FC<DetailProps> = ({ state, patch }) => (
  <SetCard>
    <ToggleItem
      label="ADB でサイレントインストール（β版）"
      desc="ADB でつながっているとき、送った .apk を adb install -r でそのままスマホに入れます。"
      checked={state.settings.adbSilentInstall}
      onChange={(v) => void patch({ adbSilentInstall: v })}
    />
  </SetCard>
);

/* ---------- クリップボード・通知 ---------- */
export const ClipDetail: React.FC<DetailProps> = ({ state, patch }) => {
  const s = state.settings;
  return (
    <SetCard>
      <ToggleItem
        label="ユニバーサルクリップボード"
        desc="PC とスマホのクリップボード（文字・画像）を自動で同期します。"
        checked={s.clipboardSyncEnabled}
        onChange={(v) => void patch({ clipboardSyncEnabled: v })}
      />
      <ToggleItem
        label="スマホの通知を PC に表示"
        desc="スマホに届いた通知を PC に表示し、一覧にも並べます。"
        checked={s.notificationMirrorEnabled}
        onChange={(v) => void patch({ notificationMirrorEnabled: v })}
      />
      <ToggleItem
        label="認証コードを自動でコピー"
        desc="通知から認証コードを見つけたら PC のクリップボードへ入れます。"
        checked={s.autoCopyOtp}
        onChange={(v) => void patch({ autoCopyOtp: v })}
      />
      <ToggleItem
        label="プライバシーモード"
        desc="通知の本文と認証コードを画面上で隠します。"
        checked={s.privacyMode}
        onChange={(v) => void patch({ privacyMode: v })}
      />
      <ToggleItem
        label="スマホの電池が少ないときに知らせる"
        desc="充電していないときに 20% 以下になったら PC へ通知します。"
        checked={s.lowBatteryNotifyEnabled}
        onChange={(v) => void patch({ lowBatteryNotifyEnabled: v })}
      />
    </SetCard>
  );
};

/* ---------- シームレスカーソル ---------- */
export const CursorDetail: React.FC<DetailProps> = ({ state, patch }) => {
  const s = state.settings;
  const cursor = state.seamlessCursor;
  const [hotkeyInput, setHotkeyInput] = useState(s.seamlessCursorHotkey);
  const [statusText, setStatusText] = useState<string | null>(null);

  useEffect(() => {
    setHotkeyInput(s.seamlessCursorHotkey);
  }, [s.seamlessCursorHotkey]);

  const handleToggleNow = async () => {
    try {
      const next = await window.linkflow.toggleSeamlessCursor();
      setStatusText(
        next.active
          ? 'スマートフォンを操作中です（反対の端か Esc で PC へ戻ります）'
          : next.standby
            ? '画面端で待機中です'
            : '停止中です'
      );
    } catch (err) {
      setStatusText(err instanceof Error ? err.message : String(err));
    }
  };

  const stateText = cursor.active ? 'スマートフォンを操作中' : cursor.standby ? '待機中' : '停止中';
  const stateTone = cursor.active ? 'ok' : cursor.standby ? 'pri' : 'mute';

  return (
    <SetCard>
      <ToggleItem
        label="シームレスカーソルを使う（β版）"
        desc="画面の端を越えるだけでスマートフォン上にカーソルが現れ、反対側の端へ戻すと PC へ復帰します（Esc でも戻れます）。"
        checked={s.seamlessCursorEnabled}
        onChange={(v) => void patch({ seamlessCursorEnabled: v })}
      />
      <SetItem
        label="いまの状態"
        desc={statusText ?? undefined}
        control={<Pill tone={stateTone}>{stateText}</Pill>}
      />
      <SegItem
        label="切り替えのきっかけ"
        options={(Object.keys(TRIGGER_LABELS) as SeamlessCursorTriggerMode[]).map((v) => ({
          value: v,
          label: TRIGGER_LABELS[v]
        }))}
        value={s.seamlessCursorTriggerMode}
        disabled={!s.seamlessCursorEnabled}
        onChange={(v) => void patch({ seamlessCursorTriggerMode: v })}
      />
      <SegItem
        label="スマートフォンがある側"
        options={[
          { value: 'left' as SeamlessCursorSide, label: '左' },
          { value: 'right' as SeamlessCursorSide, label: '右' }
        ]}
        value={s.seamlessCursorSide}
        disabled={!s.seamlessCursorEnabled}
        onChange={(v) => void patch({ seamlessCursorSide: v })}
      />
      <FieldItem
        label="切り替えのホットキー"
        desc={`いまは ${formatHotkey(s.seamlessCursorHotkey)}。待機の開始・停止、スマートフォン操作中は PC への復帰に使います。`}
        value={hotkeyInput}
        onChange={setHotkeyInput}
        placeholder="CommandOrControl+Alt+Right"
        buttonLabel="適用"
        disabled={!s.seamlessCursorEnabled}
        buttonDisabled={!hotkeyInput.trim()}
        onSubmit={() => void patch({ seamlessCursorHotkey: hotkeyInput.trim() })}
        extra={
          <button
            type="button"
            className="btn sm pri"
            disabled={!s.seamlessCursorEnabled}
            onClick={() => void handleToggleNow()}
          >
            今すぐ切替
          </button>
        }
      />
    </SetCard>
  );
};

/* ---------- 画面ミラー ---------- */
export const MirrorDetail: React.FC<DetailProps> = ({ state, patch }) => {
  const s = state.settings;
  const [pathInput, setPathInput] = useState(s.scrcpyPath);

  useEffect(() => {
    setPathInput(s.scrcpyPath);
  }, [s.scrcpyPath]);

  const found = state.scrcpyStatus.installed
    ? `導入済み: ${state.scrcpyStatus.executablePath ?? ''}`
    : '未検出';

  return (
    <SetCard>
      <ToggleItem
        label="音声も PC へ転送"
        checked={s.scrcpyAudioEnabled}
        onChange={(v) => void patch({ scrcpyAudioEnabled: v })}
      />
      <FieldItem
        label="scrcpy.exe の場所"
        desc={`空欄なら PATH と pc/bin/scrcpy から自動で探します。（${found}）`}
        value={pathInput}
        onChange={setPathInput}
        placeholder="C:\tools\scrcpy\scrcpy.exe"
        buttonLabel="保存"
        onSubmit={() => void patch({ scrcpyPath: pathInput.trim() })}
      />
    </SetCard>
  );
};

/* ---------- ワイヤレス ADB ---------- */
export const AdbDetail: React.FC<DetailProps> = ({ state }) => {
  const { say } = useToast();
  const { status, setStatus, busy, setBusy } = useScrcpyStatus(state);
  const [addressInput, setAddressInput] = useState(state.settings.wirelessAdbAddress || '');
  const [pairOpen, setPairOpen] = useState(false);
  const [pairAddr, setPairAddr] = useState('');
  const [pairCode, setPairCode] = useState('');

  useEffect(() => {
    if (state.settings.wirelessAdbAddress) {
      setAddressInput(state.settings.wirelessAdbAddress);
    }
  }, [state.settings.wirelessAdbAddress]);

  const hintIp =
    state.connection.activeHost && state.connection.activeHost !== '__relay__'
      ? state.connection.activeHost
      : state.pairedDevice?.lastLanIp ?? null;

  const run = async (task: () => Promise<void>) => {
    setBusy(true);
    try {
      await task();
    } catch (err) {
      say(err instanceof Error ? err.message : String(err), 'err');
    } finally {
      setBusy(false);
    }
  };

  const handleConnect = () => {
    const addr = addressInput.trim();
    if (!addr) {
      say('接続先の IP:ポート（例: 192.168.1.101:5555）を入力してください', 'warn');
      return;
    }
    void run(async () => {
      setStatus(await window.linkflow.adbConnect(addr));
      say(`ワイヤレス ADB で接続しました: ${addr}`);
    });
  };

  const handleDisconnect = () =>
    void run(async () => {
      setStatus(await window.linkflow.adbDisconnect());
      say('ワイヤレス ADB の接続を切りました');
    });

  const handleEnableTcpip = () =>
    void run(async () => {
      const res = await window.linkflow.adbEnableTcpip(hintIp ?? undefined);
      setStatus(res.status);
      if (res.address) setAddressInput(res.address);
      say(res.detail);
    });

  const handlePair = () => {
    if (!pairAddr.trim() || !pairCode.trim()) return;
    void run(async () => {
      const res = await window.linkflow.adbPair(pairAddr.trim(), pairCode.trim());
      setPairCode('');
      setPairOpen(false);
      say(`ペアリングしました: ${res.output}`);
    });
  };

  const count = status.adbDevices.length;
  const connectedText =
    count > 0
      ? `接続中: ${status.adbDevices.join(', ')}`
      : status.adbAvailable
        ? '接続中の端末はありません'
        : 'adb コマンドが見つかりません';

  return (
    <div className="stack-14">
      <SetCard>
        <FieldItem
          label="スマートフォンの IP:ポート"
          desc={`${connectedText}。スマートフォンの「開発者向けオプション > ワイヤレスデバッグ」に出る「IP アドレスとポート」を入れます。`}
          value={addressInput}
          onChange={setAddressInput}
          placeholder="192.168.1.101:5555"
          buttonLabel="接続"
          primary
          buttonDisabled={busy || !addressInput.trim()}
          onSubmit={handleConnect}
          extra={
            <>
              {hintIp && (
                <button
                  type="button"
                  className="btn sm"
                  onClick={() => setAddressInput(`${hintIp}:5555`)}
                >
                  IP を入れる
                </button>
              )}
              <button type="button" className="btn sm" disabled={busy} onClick={handleDisconnect}>
                切断
              </button>
            </>
          }
        />
        <ActionItem
          label="USB でつないだスマートフォンを Wi-Fi 接続に切り替え"
          desc="ポート 5555 で待ち受けるように設定します（USB ケーブルを一度つなぎます）。"
          buttonLabel="切り替える"
          disabled={busy}
          onClick={handleEnableTcpip}
        />
      </SetCard>

      <section className="card" style={{ padding: '14px 16px', gap: 10 }}>
        <button
          type="button"
          className="fold-head"
          aria-expanded={pairOpen}
          onClick={() => setPairOpen((v) => !v)}
        >
          <Icon name="chevron" size={16} />
          初回だけ: 6 桁のコードでペアリング
        </button>
        {pairOpen && (
          <form
            style={{ display: 'flex', flexDirection: 'column', gap: 8 }}
            onSubmit={(e) => {
              e.preventDefault();
              handlePair();
            }}
          >
            <div className="text-13 muted">
              スマートフォンのワイヤレスデバッグ画面で「ペアリングコードによるデバイスのペア設定」を開くと出る、IP:ポートと 6 桁のコードを入れます。
            </div>
            <div style={{ display: 'grid', gridTemplateColumns: 'minmax(0, 1.4fr) minmax(0, 1fr) auto', gap: 8 }}>
              <Field
                label="ペアリング用 IP:ポート"
                small
                mono
                placeholder="IP:ポート（ペアリング用）"
                value={pairAddr}
                onChange={(e) => setPairAddr(e.target.value)}
              />
              <Field
                label="6 桁のコード"
                small
                mono
                inputMode="numeric"
                placeholder="6 桁のコード"
                value={pairCode}
                onChange={(e) => setPairCode(e.target.value)}
              />
              <button
                type="submit"
                className="btn sm pri"
                disabled={busy || !pairAddr.trim() || !pairCode.trim()}
              >
                ペアリング
              </button>
            </div>
          </form>
        )}
      </section>

      {status.guideMessage && (
        <div className="banner info">
          <div>
            <div style={{ fontWeight: 600, color: 'var(--ink)' }}>β版機能利用のための設定ガイド</div>
            <div>{status.guideMessage}</div>
          </div>
        </div>
      )}
    </div>
  );
};

/* ---------- リモート電源操作 ---------- */
export const PowerDetail: React.FC<DetailProps> = ({ state, patch }) => (
  <SetCard>
    <ToggleItem
      label="スマホからのロック・スリープを受け付ける"
      desc="スマホのリモコンにある、PC のロック・スリープ操作を使えるようにします。"
      checked={state.settings.allowRemotePowerControl}
      onChange={(v) => void patch({ allowRemotePowerControl: v })}
    />
  </SetCard>
);

/* ---------- エッジドロップ ---------- */
export const EdgeDetail: React.FC<DetailProps> = ({ state, patch }) => {
  const s = state.settings;
  return (
    <SetCard>
      <ToggleItem
        label="エッジドロップを使う"
        desc="ファイルを画面の端へ持っていくとバーが広がり、落とすとスマホへ送ります。"
        checked={s.edgeDropEnabled}
        onChange={(v) => void patch({ edgeDropEnabled: v })}
      />
      <SegItem
        label="表示する側"
        options={[
          { value: 'left' as 'left' | 'right', label: '左端' },
          { value: 'right' as 'left' | 'right', label: '右端' }
        ]}
        value={s.edgeDropSide}
        disabled={!s.edgeDropEnabled}
        onChange={(v) => void patch({ edgeDropSide: v })}
      />
      <SliderItem
        label="縦の位置（上端 0% 〜 下端 100%）"
        valueText={`${s.edgeDropVerticalPos}%`}
        min={0}
        max={100}
        value={s.edgeDropVerticalPos}
        disabled={!s.edgeDropEnabled}
        onChange={(v) => void patch({ edgeDropVerticalPos: v }, null)}
      />
      <SliderItem
        label="バーの長さ"
        valueText={`${s.edgeDropHeight} px`}
        min={80}
        max={400}
        step={10}
        value={s.edgeDropHeight}
        disabled={!s.edgeDropEnabled}
        onChange={(v) => void patch({ edgeDropHeight: v }, null)}
      />
    </SetCard>
  );
};

/* ---------- クイック送信ホットキー ---------- */
export const KeyDetail: React.FC<DetailProps> = ({ state, patch }) => {
  const s = state.settings;
  const [hotkeyInput, setHotkeyInput] = useState(s.hotkey);

  useEffect(() => {
    setHotkeyInput(s.hotkey);
  }, [s.hotkey]);

  return (
    <SetCard>
      <ToggleItem
        label="クイック送信ホットキーを使う"
        desc="PC のクリップボードの画像・URL・テキストを、すぐスマホへ送ります。"
        checked={s.hotkeyEnabled}
        onChange={(v) => void patch({ hotkeyEnabled: v })}
      />
      <SegItem
        label="キーの組み合わせ"
        options={HOTKEY_PRESETS.map((p) => ({ value: p, label: formatHotkey(p) }))}
        value={HOTKEY_PRESETS.includes(s.hotkey) ? s.hotkey : null}
        disabled={!s.hotkeyEnabled}
        onChange={(v) => {
          setHotkeyInput(v);
          void patch({ hotkey: v });
        }}
      />
      <FieldItem
        label="自由に入力"
        desc="例: CommandOrControl+Shift+S"
        value={hotkeyInput}
        onChange={setHotkeyInput}
        placeholder="CommandOrControl+Shift+S"
        buttonLabel="適用"
        disabled={!s.hotkeyEnabled}
        buttonDisabled={!hotkeyInput.trim()}
        onSubmit={() => void patch({ hotkey: hotkeyInput.trim() })}
      />
    </SetCard>
  );
};

/* ---------- 起動時に開始 ---------- */
const updateDescription = (update: UpdateState): string => {
  switch (update.phase) {
    case 'unsupported':
      return 'この起動方法では自動で更新できません。インストーラーで入れた LinkFlow で使えます。';
    case 'checking':
      return '確認しています…';
    case 'latest':
      return `今の ${update.currentVersion} が最新です。`;
    case 'downloading':
      return `${update.version} をダウンロードしています（${update.percent ?? 0}%）`;
    case 'ready':
      return `${update.version} の準備ができました。LinkFlow を終了したときにも更新されます。`;
    case 'error':
      return update.message ?? '更新を確認できませんでした。';
    default:
      return `今の版は ${update.currentVersion} です。`;
  }
};

/** 自動更新（Git 版だけ） */
export const UpdateDetail: React.FC<DetailProps> = ({ state, patch }) => {
  const { say } = useToast();
  const { update } = state;
  const ready = update.phase === 'ready';
  const working = update.phase === 'checking' || update.phase === 'downloading';

  const run = async () => {
    try {
      if (ready) {
        await window.linkflow.installUpdate();
      } else {
        await window.linkflow.checkForUpdate();
      }
    } catch (err) {
      say(err instanceof Error ? err.message : '更新できませんでした', 'err');
    }
  };

  return (
    <SetCard>
      <ActionItem
        label={ready ? `LinkFlow ${update.version} に更新できます` : 'LinkFlow の更新'}
        desc={updateDescription(update)}
        buttonLabel={ready ? '再起動して更新' : '更新を確認'}
        primary={ready}
        disabled={working || update.phase === 'unsupported'}
        onClick={() => void run()}
      />
      <ToggleItem
        label="自動で更新する"
        desc="GitHub に新しい版が出ていないか 1 日 1 回確認し、裏でダウンロードします。"
        checked={state.settings.autoUpdateEnabled}
        disabled={update.phase === 'unsupported'}
        onChange={(v) => void patch({ autoUpdateEnabled: v })}
      />
    </SetCard>
  );
};

export const StartDetail: React.FC<DetailProps> = ({ state, patch }) => (
  <SetCard>
    <ToggleItem
      label="Windows にサインインしたら LinkFlow を起動"
      desc="タスクバーの通知領域に常駐します。"
      checked={state.settings.openAtLogin}
      onChange={(v) => void patch({ openAtLogin: v })}
    />
  </SetCard>
);
