import React, { useState } from 'react';
import type { LinkFlowStateSnapshot } from '../electron/types';
import { Icon } from './ui/Icon';
import { hotkeyParts } from './ui/format';
import { Card, Pill, type PillTone } from './ui/parts';
import { useToast } from './ui/Toast';
import { useScrcpyStatus } from './ui/useScrcpyStatus';

interface PhoneMirrorPanelProps {
  state: LinkFlowStateSnapshot;
}

export const PhoneMirrorPanel: React.FC<PhoneMirrorPanelProps> = ({ state }) => {
  const { say } = useToast();
  const { status: scrcpyStatus, setStatus: setScrcpyStatus, busy: scrcpyBusy, setBusy: setScrcpyBusy } =
    useScrcpyStatus(state);
  const [togglingFind, setTogglingFind] = useState(false);

  const cursor = state.seamlessCursor;
  const sideLabel = cursor.side === 'left' ? '左端' : '右端';

  const refreshAfterError = async () => {
    const refreshed = await window.linkflow.getScrcpyStatus().catch(() => null);
    if (refreshed) setScrcpyStatus(refreshed);
  };

  const handleLaunchScrcpy = async () => {
    setScrcpyBusy(true);
    try {
      setScrcpyStatus(await window.linkflow.launchScrcpy());
      say('scrcpy 画面ミラーリングを起動しました');
    } catch (err) {
      say(err instanceof Error ? err.message : String(err));
      await refreshAfterError();
    } finally {
      setScrcpyBusy(false);
    }
  };

  const handleStopScrcpy = async () => {
    setScrcpyBusy(true);
    try {
      setScrcpyStatus(await window.linkflow.stopScrcpy());
      say('scrcpy 画面ミラーリングを終了しました');
    } catch (err) {
      say(err instanceof Error ? err.message : String(err));
    } finally {
      setScrcpyBusy(false);
    }
  };

  const handleRefreshScrcpy = async () => {
    setScrcpyBusy(true);
    try {
      setScrcpyStatus(await window.linkflow.getScrcpyStatus());
      say('スマホ操作の状態を確認しました');
    } catch (err) {
      say(err instanceof Error ? err.message : String(err));
    } finally {
      setScrcpyBusy(false);
    }
  };

  const handleStartSeamlessStandby = async () => {
    setScrcpyBusy(true);
    try {
      setScrcpyStatus(await window.linkflow.launchScrcpyCursor());
      say(`シームレスカーソルの待機を始めました（PC の${sideLabel}を越えるとスマートフォンへ移動します）`);
    } catch (err) {
      say(err instanceof Error ? err.message : String(err));
      await refreshAfterError();
    } finally {
      setScrcpyBusy(false);
    }
  };

  const handleStopSeamlessStandby = async () => {
    setScrcpyBusy(true);
    try {
      setScrcpyStatus(await window.linkflow.stopScrcpyCursor());
      say('シームレスカーソルの待機を止めました');
    } catch (err) {
      say(err instanceof Error ? err.message : String(err));
    } finally {
      setScrcpyBusy(false);
    }
  };

  const handleEnterCursorNow = async () => {
    try {
      await window.linkflow.toggleSeamlessCursor();
    } catch (err) {
      say(err instanceof Error ? err.message : String(err));
    }
  };

  const handleToggleFindPhone = async () => {
    setTogglingFind(true);
    try {
      const active = await window.linkflow.toggleFindPhone();
      say(active ? 'スマホを鳴らしています' : 'スマホの鳴動を止めました');
    } catch (e) {
      say(e instanceof Error ? e.message : 'スマホの鳴動操作に失敗しました');
    } finally {
      setTogglingFind(false);
    }
  };

  // シームレスカーソルカードの表示内容
  let curState: string;
  let curTone: PillTone;
  let curIconClass: string;
  let curDesc: string;
  let mainLabel: string;
  let mainAction: () => void;
  let mainDisabled = false;
  let subLabel: string | null = null;
  const edgeText =
    cursor.triggerMode === 'edge_dwell'
      ? `PC の${sideLabel}で 400ms 止まると`
      : `PC の${sideLabel}を越えると`;

  if (cursor.active) {
    curState = 'スマートフォンを操作中';
    curTone = 'ok';
    curIconClass = ' ok';
    curDesc = 'マウスとキーボードの入力はスマートフォンへ送られています。反対の端か Esc で PC に戻ります。';
    mainLabel = 'PC に戻す';
    mainAction = () => void handleEnterCursorNow();
    subLabel = '待機を停止';
  } else if (cursor.standby) {
    curState = '待機中';
    curTone = 'pri';
    curIconClass = ' pri';
    curDesc =
      cursor.triggerMode === 'hotkey_only'
        ? 'ホットキーのみの設定のため、画面端では移りません。キーでスマートフォンへ切り替えます。'
        : `${edgeText}スマートフォンを操作できます。反対の端か Esc で PC に戻ります。`;
    mainLabel = '今すぐスマートフォンへ';
    mainAction = () => void handleEnterCursorNow();
    subLabel = '待機を停止';
  } else {
    curState = '停止中';
    curTone = 'mute';
    curIconClass = '';
    curDesc =
      cursor.triggerMode === 'hotkey_only'
        ? '待機を始めると、ホットキーでスマートフォンへ切り替えられます。'
        : cursor.triggerMode === 'edge_dwell'
          ? `待機を始めると、PC の${sideLabel}で 400ms 止めたカーソルがスマートフォンへ移ります。`
          : `待機を始めると、PC の${sideLabel}を越えたカーソルがスマートフォンへ移ります。`;
    mainLabel = scrcpyBusy ? '準備中...' : '待機を開始';
    mainAction = () => void handleStartSeamlessStandby();
    mainDisabled = scrcpyBusy || !scrcpyStatus.installed;
  }

  const adbCount = scrcpyStatus.adbDevices.length;
  const adbText =
    adbCount > 0
      ? `ADB（β版）: ${adbCount} 台接続中（${scrcpyStatus.adbDevices.join(', ')}）`
      : scrcpyStatus.adbAvailable
        ? 'ADB（β版）: 接続中の端末はありません'
        : 'ADB（β版）: adb コマンドが見つかりません';
  const adbDotClass = adbCount > 0 ? 'ok' : scrcpyStatus.adbAvailable ? 'warn' : 'err';
  const errorText = cursor.lastError ?? scrcpyStatus.lastError;

  return (
    <div className="grid-2">
      <Card className={`span-all cursor-card`}>
        <span className={`cursor-card-icon${curIconClass}`}>
          <Icon name="cursor" size={26} strokeWidth={1.9} />
        </span>
        <div style={{ flex: 1, minWidth: 0, display: 'flex', flexDirection: 'column', gap: 4 }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
            <h2 style={{ margin: 0, fontSize: 16, fontWeight: 600 }}>シームレスカーソル</h2>
            <Pill tone="warn" small>β版</Pill>
            <Pill tone={curTone}>{curState}</Pill>
          </div>
          <div className="text-13 muted">{curDesc}</div>
          <div className="muted small" style={{ display: 'flex', gap: 4, alignItems: 'center', flexWrap: 'wrap' }}>
            {hotkeyParts(cursor.hotkey).map((k, i) => (
              <React.Fragment key={`${k}-${i}`}>
                {i > 0 && '+'}
                <kbd className="kbd">{k}</kbd>
              </React.Fragment>
            ))}
            <span style={{ marginLeft: 4 }}>でも切り替え</span>
          </div>
        </div>
        <div className="cursor-actions">
          <button
            type="button"
            className="btn pri lg"
            disabled={mainDisabled}
            onClick={mainAction}
          >
            {mainLabel}
          </button>
          {subLabel && (
            <button
              type="button"
              className="btn"
              disabled={scrcpyBusy}
              onClick={() => void handleStopSeamlessStandby()}
            >
              {subLabel}
            </button>
          )}
        </div>
      </Card>

      <Card
        title="画面ミラー（β版）"
        right={<Pill tone={scrcpyStatus.running ? 'ok' : 'mute'}>{scrcpyStatus.running ? 'ミラー中' : '停止中'}</Pill>}
      >
        <div className="text-13 muted">
          スマホの画面を PC の別ウィンドウに映して、マウスとキーボードで操作します。
        </div>
        {scrcpyStatus.running ? (
          <button
            type="button"
            className="btn lg"
            disabled={scrcpyBusy}
            onClick={() => void handleStopScrcpy()}
          >
            <Icon name="device" />
            ミラーを停止
          </button>
        ) : (
          <button
            type="button"
            className="btn pri lg"
            disabled={scrcpyBusy || !scrcpyStatus.installed}
            onClick={() => void handleLaunchScrcpy()}
          >
            <Icon name="device" />
            ミラーを起動（60fps）
          </button>
        )}
        {!scrcpyStatus.installed && (
          <div className="muted small">
            scrcpy が見つかりません。設定の「画面ミラー（scrcpy・β版）」で場所を指定できます。
          </div>
        )}
      </Card>

      <Card title="スマホ">
        <button
          type="button"
          className={`btn lg${state.findPhoneActive ? ' danger' : ''}`}
          disabled={!state.pairedDevice || togglingFind}
          onClick={() => void handleToggleFindPhone()}
        >
          <Icon name="bell" />
          {togglingFind ? '送信中...' : state.findPhoneActive ? '鳴動を止める' : 'スマホを鳴らして探す'}
        </button>
        <div style={{ display: 'flex', alignItems: 'center', gap: 8 }} className="text-13 muted">
          <span
            className="status-dot"
            style={{
              width: 8,
              height: 8,
              background:
                adbDotClass === 'ok' ? 'var(--ok)' : adbDotClass === 'warn' ? 'var(--warn-text)' : 'var(--err-text)'
            }}
          />
          <span style={{ flex: 1, minWidth: 0 }} className="ellipsis" title={adbText}>
            {adbText}
          </span>
          <button
            type="button"
            className="btn xs"
            disabled={scrcpyBusy}
            onClick={() => void handleRefreshScrcpy()}
          >
            状態を再確認
          </button>
        </div>
      </Card>

      {errorText && (
        <div className="banner err span-all" role="alert">
          <Icon name="alert" />
          {errorText}
        </div>
      )}
      {scrcpyStatus.guideMessage && (
        <div className="banner info span-all">
          <div>
            <div style={{ fontWeight: 600, color: 'var(--ink)' }}>β版機能利用のための設定ガイド</div>
            <div>{scrcpyStatus.guideMessage}</div>
          </div>
        </div>
      )}
    </div>
  );
};
