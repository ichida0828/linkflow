import type { LinkFlowBridgeApi } from '../electron/types';

declare global {
  interface Window {
    linkflow: LinkFlowBridgeApi;
  }
  /** ビルド時に Vite の define で埋め込まれる版（'git' / 'store'） */
  const __LINKFLOW_EDITION__: string | undefined;
}

export {};
