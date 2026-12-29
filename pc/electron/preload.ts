import { contextBridge, ipcRenderer, webUtils } from 'electron';
import type {
  CameraScanMode,
  PhotoItem
} from './protocol';
import type { FeedbackPreview, FeedbackResult, FeedbackSendRequest } from './feedback';
import type { UpdateState } from './updater';
import type {
  AppSettings,
  ClipboardHistoryItem,
  ConnectionDiagnosticsResult,
  ConnectionState,
  LaserState,
  LinkFlowBridgeApi,
  LinkFlowStateSnapshot,
  PairingDisplayInfo,
  PhotoTrayItem,
  ScrcpyStatus,
  SeamlessCursorStatus,
  TransferRecord
} from './types';

/**
 * 状態スナップショットに複数端末のフィールドが無い場合（古い本体が動いたまま画面だけ新しくなったとき）に
 * 画面が落ちないよう、既定値を補う（preload は単一ファイルで動くので、ここに置く）。
 */
function withMultiDeviceDefaults(snapshot: LinkFlowStateSnapshot): LinkFlowStateSnapshot {
  if (Array.isArray(snapshot.devices) && typeof snapshot.maxPairedDevices === 'number') {
    return snapshot;
  }
  return {
    ...snapshot,
    edition: snapshot.edition ?? 'git',
    devices: Array.isArray(snapshot.devices) ? snapshot.devices : [],
    activeDeviceId: snapshot.activeDeviceId ?? snapshot.pairedDevice?.deviceId ?? null,
    maxPairedDevices: typeof snapshot.maxPairedDevices === 'number' ? snapshot.maxPairedDevices : 5
  };
}

/**
 * 本体の処理を呼ぶ。失敗すると Electron が「Error invoking remote method '...': Error: 」を前に付けるので、
 * 画面にそのまま出せる文だけに戻す。
 */
async function invoke(channel: string, ...args: unknown[]): Promise<unknown> {
  try {
    return await ipcRenderer.invoke(channel, ...args);
  } catch (e) {
    const raw = e instanceof Error ? e.message : String(e);
    throw new Error(raw.replace(/^Error invoking remote method '[^']*': (?:[A-Za-z]*Error: )?/, ''));
  }
}

const api: LinkFlowBridgeApi = {
  onLaserState: (cb) => {
    const listener = (_event: Electron.IpcRendererEvent, state: LaserState) => {
      cb(state);
    };
    ipcRenderer.on('linkflow:laser-state', listener);
    return () => {
      ipcRenderer.removeListener('linkflow:laser-state', listener);
    };
  },

  getState: () =>
    (invoke('linkflow:get-state') as Promise<LinkFlowStateSnapshot>).then(
      withMultiDeviceDefaults
    ),

  onStateUpdated: (cb) => {
    const listener = (_event: Electron.IpcRendererEvent, snapshot: LinkFlowStateSnapshot) => {
      cb(withMultiDeviceDefaults(snapshot));
    };
    ipcRenderer.on('linkflow:state-updated', listener);
    return () => {
      ipcRenderer.removeListener('linkflow:state-updated', listener);
    };
  },

  onPhotoAdded: (cb) => {
    const listener = (_event: Electron.IpcRendererEvent, item: PhotoItem) => {
      cb(item);
    };
    ipcRenderer.on('linkflow:photo-added', listener);
    return () => {
      ipcRenderer.removeListener('linkflow:photo-added', listener);
    };
  },

  generatePairing: () =>
    invoke('linkflow:generate-pairing') as Promise<PairingDisplayInfo>,

  unpairDevice: (deviceId?: string) =>
    (invoke('linkflow:unpair-device', deviceId) as Promise<LinkFlowStateSnapshot>).then(
      withMultiDeviceDefaults
    ),

  selectDevice: (deviceId: string) =>
    (invoke('linkflow:select-device', deviceId) as Promise<LinkFlowStateSnapshot>).then(
      withMultiDeviceDefaults
    ),

  updateSettings: (partial: Partial<AppSettings>) =>
    invoke('linkflow:update-settings', partial) as Promise<AppSettings>,

  pickFolder: (kind: 'photos' | 'downloads') =>
    invoke('linkflow:pick-folder', kind) as Promise<string | null>,

  sendFiles: (filePaths: string[]) =>
    invoke('linkflow:send-files', filePaths) as Promise<TransferRecord[]>,

  sendUrl: (url: string) =>
    invoke('linkflow:send-url', url) as Promise<TransferRecord>,

  fetchRecentPhotos: (limit = 24) =>
    invoke('linkflow:fetch-recent-photos', limit) as Promise<{
      isMetered: boolean;
      items: PhotoTrayItem[];
    }>,

  fetchPhotoThumb: (photo: PhotoItem) =>
    invoke('linkflow:fetch-photo-thumb', photo) as Promise<PhotoTrayItem>,

  fetchPhotoFullAndCopy: (photo: PhotoItem) =>
    invoke('linkflow:fetch-photo-full-and-copy', photo) as Promise<{
      savedPath: string;
      copied: boolean;
    }>,

  startPhotoDrag: (photo: PhotoItem) =>
    invoke('linkflow:start-photo-drag', photo) as Promise<void>,

  openSavedPath: (targetPath: string) =>
    invoke('linkflow:open-saved-path', targetPath) as Promise<void>,

  openReceivedFile: (targetPath: string) =>
    invoke('linkflow:open-received-file', targetPath) as Promise<boolean>,

  openDownloadsFolder: () => invoke('linkflow:open-downloads-folder') as Promise<boolean>,

  triggerKnock: () =>
    invoke('linkflow:trigger-knock') as Promise<ConnectionState>,

  edgeDropSetExpanded: (expanded: boolean) =>
    invoke('linkflow:edge-drop-set-expanded', expanded) as Promise<void>,

  sendClipboardText: (text: string) =>
    invoke('linkflow:send-clipboard-text', text) as Promise<ClipboardHistoryItem>,

  replyNotification: (key: string, text: string, deviceId?: string) =>
    invoke('linkflow:reply-notification', key, text, deviceId) as Promise<boolean>,

  dismissNotification: (key: string, deviceId?: string) =>
    invoke('linkflow:dismiss-notification', key, deviceId) as Promise<void>,

  toggleFindPhone: (action?: 'start' | 'stop') =>
    invoke('linkflow:toggle-find-phone', action) as Promise<boolean>,

  togglePrivacyMode: () =>
    invoke('linkflow:toggle-privacy-mode') as Promise<AppSettings>,

  launchScrcpy: () => invoke('linkflow:launch-scrcpy') as Promise<ScrcpyStatus>,

  stopScrcpy: () => invoke('linkflow:stop-scrcpy') as Promise<ScrcpyStatus>,

  getScrcpyStatus: () => invoke('linkflow:get-scrcpy-status') as Promise<ScrcpyStatus>,

  adbPair: (hostPort: string, pairingCode: string) =>
    invoke('linkflow:adb-pair', hostPort, pairingCode) as Promise<{
      ok: boolean;
      output: string;
    }>,

  adbConnect: (hostPort: string) =>
    invoke('linkflow:adb-connect', hostPort) as Promise<ScrcpyStatus>,

  adbDisconnect: (hostPort?: string) =>
    invoke('linkflow:adb-disconnect', hostPort) as Promise<ScrcpyStatus>,

  adbEnableTcpip: (targetIp?: string) =>
    invoke('linkflow:adb-enable-tcpip', targetIp) as Promise<{
      ok: boolean;
      address: string | null;
      status: ScrcpyStatus;
      detail: string;
    }>,

  launchScrcpyCursor: () =>
    invoke('linkflow:launch-scrcpy-cursor') as Promise<ScrcpyStatus>,

  stopScrcpyCursor: () =>
    invoke('linkflow:stop-scrcpy-cursor') as Promise<ScrcpyStatus>,

  toggleSeamlessCursor: () =>
    invoke('linkflow:toggle-seamless-cursor') as Promise<SeamlessCursorStatus>,

  requestCameraScan: (mode: CameraScanMode) =>
    invoke('linkflow:request-camera-scan', mode) as Promise<{
      ok: boolean;
      requestId: string;
      via: 'ws' | 'http';
    }>,

  runConnectionDiagnostics: () =>
    invoke('linkflow:run-connection-diagnostics') as Promise<ConnectionDiagnosticsResult>,

  getFeedbackPreview: () =>
    invoke('linkflow:get-feedback-preview') as Promise<FeedbackPreview>,

  sendFeedback: (request: FeedbackSendRequest) =>
    invoke('linkflow:send-feedback', request) as Promise<FeedbackResult>,

  checkForUpdate: () => invoke('linkflow:check-update') as Promise<UpdateState>,

  installUpdate: () => invoke('linkflow:install-update') as Promise<void>,

  getDropFilePaths: (files: File[]) =>
    files
      .map((f) => {
        try {
          return webUtils.getPathForFile(f);
        } catch {
          return '';
        }
      })
      .filter((p) => p.length > 0)
};

contextBridge.exposeInMainWorld('linkflow', api);
