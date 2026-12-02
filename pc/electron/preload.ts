import { contextBridge, ipcRenderer, webUtils } from 'electron';
import type {
  CameraScanMode,
  PhoneControlCommand,
  PhotoItem,
  ScreenQuality,
  SeamlessCursorEventCommand
} from './protocol';
import type {
  AppSettings,
  ClipboardHistoryItem,
  ConnectionDiagnosticsResult,
  ConnectionState,
  LinkFlowBridgeApi,
  LinkFlowStateSnapshot,
  PairingDisplayInfo,
  PhoneScreenFramePayload,
  PhotoTrayItem,
  ScrcpyStatus,
  SeamlessCursorStatus,
  TransferRecord
} from './types';

const api: LinkFlowBridgeApi = {
  getState: () => ipcRenderer.invoke('linkflow:get-state') as Promise<LinkFlowStateSnapshot>,

  onStateUpdated: (cb) => {
    const listener = (_event: Electron.IpcRendererEvent, snapshot: LinkFlowStateSnapshot) => {
      cb(snapshot);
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
    ipcRenderer.invoke('linkflow:generate-pairing') as Promise<PairingDisplayInfo>,

  unpairDevice: () =>
    ipcRenderer.invoke('linkflow:unpair-device') as Promise<LinkFlowStateSnapshot>,

  updateSettings: (partial: Partial<AppSettings>) =>
    ipcRenderer.invoke('linkflow:update-settings', partial) as Promise<AppSettings>,

  pickFolder: (kind: 'photos' | 'downloads') =>
    ipcRenderer.invoke('linkflow:pick-folder', kind) as Promise<string | null>,

  sendFiles: (filePaths: string[]) =>
    ipcRenderer.invoke('linkflow:send-files', filePaths) as Promise<TransferRecord[]>,

  sendUrl: (url: string) =>
    ipcRenderer.invoke('linkflow:send-url', url) as Promise<TransferRecord>,

  fetchRecentPhotos: (limit = 24) =>
    ipcRenderer.invoke('linkflow:fetch-recent-photos', limit) as Promise<{
      isMetered: boolean;
      items: PhotoTrayItem[];
    }>,

  fetchPhotoFullAndCopy: (photo: PhotoItem) =>
    ipcRenderer.invoke('linkflow:fetch-photo-full-and-copy', photo) as Promise<{
      savedPath: string;
      copied: boolean;
    }>,

  startPhotoDrag: (photo: PhotoItem) =>
    ipcRenderer.invoke('linkflow:start-photo-drag', photo) as Promise<void>,

  openSavedPath: (targetPath: string) =>
    ipcRenderer.invoke('linkflow:open-saved-path', targetPath) as Promise<void>,

  triggerKnock: () =>
    ipcRenderer.invoke('linkflow:trigger-knock') as Promise<ConnectionState>,

  edgeDropSetExpanded: (expanded: boolean) =>
    ipcRenderer.invoke('linkflow:edge-drop-set-expanded', expanded) as Promise<void>,

  sendClipboardText: (text: string) =>
    ipcRenderer.invoke('linkflow:send-clipboard-text', text) as Promise<ClipboardHistoryItem>,

  replyNotification: (key: string, text: string) =>
    ipcRenderer.invoke('linkflow:reply-notification', key, text) as Promise<boolean>,

  dismissNotification: (key: string) =>
    ipcRenderer.invoke('linkflow:dismiss-notification', key) as Promise<void>,

  toggleFindPhone: (action?: 'start' | 'stop') =>
    ipcRenderer.invoke('linkflow:toggle-find-phone', action) as Promise<boolean>,

  togglePrivacyMode: () =>
    ipcRenderer.invoke('linkflow:toggle-privacy-mode') as Promise<AppSettings>,

  onPhoneScreenFrame: (cb) => {
    const listener = (_event: Electron.IpcRendererEvent, frame: PhoneScreenFramePayload) => {
      cb(frame);
    };
    ipcRenderer.on('linkflow:phone-screen-frame', listener);
    return () => {
      ipcRenderer.removeListener('linkflow:phone-screen-frame', listener);
    };
  },

  startPhoneScreenMirror: (quality: ScreenQuality = 'normal') =>
    ipcRenderer.invoke('linkflow:start-phone-screen-mirror', quality) as Promise<{ active: boolean }>,

  stopPhoneScreenMirror: () =>
    ipcRenderer.invoke('linkflow:stop-phone-screen-mirror') as Promise<{ active: boolean }>,

  sendPhoneControl: (command: PhoneControlCommand) =>
    ipcRenderer.invoke('linkflow:send-phone-control', command) as Promise<boolean>,

  launchScrcpy: () => ipcRenderer.invoke('linkflow:launch-scrcpy') as Promise<ScrcpyStatus>,

  stopScrcpy: () => ipcRenderer.invoke('linkflow:stop-scrcpy') as Promise<ScrcpyStatus>,

  getScrcpyStatus: () => ipcRenderer.invoke('linkflow:get-scrcpy-status') as Promise<ScrcpyStatus>,

  adbPair: (hostPort: string, pairingCode: string) =>
    ipcRenderer.invoke('linkflow:adb-pair', hostPort, pairingCode) as Promise<{
      ok: boolean;
      output: string;
    }>,

  adbConnect: (hostPort: string) =>
    ipcRenderer.invoke('linkflow:adb-connect', hostPort) as Promise<ScrcpyStatus>,

  adbDisconnect: (hostPort?: string) =>
    ipcRenderer.invoke('linkflow:adb-disconnect', hostPort) as Promise<ScrcpyStatus>,

  adbEnableTcpip: (targetIp?: string) =>
    ipcRenderer.invoke('linkflow:adb-enable-tcpip', targetIp) as Promise<{
      ok: boolean;
      address: string | null;
      status: ScrcpyStatus;
      detail: string;
    }>,

  launchScrcpyCursor: () =>
    ipcRenderer.invoke('linkflow:launch-scrcpy-cursor') as Promise<ScrcpyStatus>,

  stopScrcpyCursor: () =>
    ipcRenderer.invoke('linkflow:stop-scrcpy-cursor') as Promise<ScrcpyStatus>,

  toggleSeamlessCursor: () =>
    ipcRenderer.invoke('linkflow:toggle-seamless-cursor') as Promise<SeamlessCursorStatus>,

  exitSeamlessCursor: () =>
    ipcRenderer.invoke('linkflow:exit-seamless-cursor') as Promise<SeamlessCursorStatus>,

  sendSeamlessCursorEvent: (command: SeamlessCursorEventCommand) => {
    ipcRenderer.send('linkflow:seamless-cursor-event', command);
  },

  requestCameraScan: (mode: CameraScanMode) =>
    ipcRenderer.invoke('linkflow:request-camera-scan', mode) as Promise<{
      ok: boolean;
      requestId: string;
      via: 'ws' | 'http';
    }>,

  runConnectionDiagnostics: () =>
    ipcRenderer.invoke('linkflow:run-connection-diagnostics') as Promise<ConnectionDiagnosticsResult>,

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
