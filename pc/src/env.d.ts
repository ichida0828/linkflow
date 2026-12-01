import type { LinkFlowBridgeApi } from '../electron/types';

declare global {
  interface Window {
    linkflow: LinkFlowBridgeApi;
  }
}

export {};
