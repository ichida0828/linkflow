import { useEffect, useState } from 'react';
import type { LinkFlowStateSnapshot, ScrcpyStatus } from '../../electron/types';

/**
 * scrcpy / ADB の状態を画面側で持つフック。
 * 状態スナップショットの更新に追従しつつ、操作の戻り値（最新状態）もすぐ反映できる。
 */
export function useScrcpyStatus(state: LinkFlowStateSnapshot) {
  const [status, setStatus] = useState<ScrcpyStatus>(state.scrcpyStatus);
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    setStatus(state.scrcpyStatus);
  }, [state.scrcpyStatus]);

  useEffect(() => {
    void window.linkflow
      .getScrcpyStatus()
      .then((next) => setStatus(next))
      .catch(() => undefined);
  }, []);

  return { status, setStatus, busy, setBusy };
}
