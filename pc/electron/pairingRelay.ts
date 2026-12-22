import { isValidHttpUrl } from './protocol';
import type { RelayTunnelClientOptions } from './relayTunnel';

/** 待機用トンネルに必要な最小限の形（テストで差し替えやすくする） */
export interface PairingTunnel {
  start(): void;
  stop(): void;
}

/** ペアリング成功から中継の待機を止めるまでの猶予（返事がスマホに届くまで） */
export const PAIRING_RELAY_STOP_GRACE_MS = 10_000;

export type PairingTunnelFactory = (options: RelayTunnelClientOptions) => PairingTunnel;

export interface PairingRelayStartParams {
  relayUrl: string;
  pairToken: string;
  expiresAt: number;
  localPcPort: () => number;
  pcCertFingerprint: () => string;
}

/** 中継を使える設定か（URL が有効で、中継を使わない設定になっていない） */
export function canUsePairingRelay(settings: { relayEnabled: boolean; relayUrl: string }): boolean {
  const url = settings.relayUrl.trim();
  return settings.relayEnabled && url.length > 0 && isValidHttpUrl(url);
}

/**
 * QR ペアリング中だけ、pairToken を使った中継の待機（purpose=pair）を 1 本だけ持つ。
 * 止める条件: 新しい QR / ペアリング成功 / 期限切れ / アプリ終了。
 */
export class PairingRelayManager {
  private tunnel: PairingTunnel | null = null;
  private timer: ReturnType<typeof setTimeout> | null = null;

  constructor(
    private readonly createTunnel: PairingTunnelFactory,
    private readonly now: () => number = Date.now
  ) {}

  /** 待機中か */
  isActive(): boolean {
    return this.tunnel !== null;
  }

  /** 前の待機を止めて、新しい待機を始める。期限が過ぎていれば何もしない */
  start(params: PairingRelayStartParams): boolean {
    this.stop();
    const remaining = params.expiresAt - this.now();
    if (remaining <= 0) return false;

    const tunnel = this.createTunnel({
      relayUrl: params.relayUrl,
      authToken: params.pairToken,
      purpose: 'pair',
      localPcPort: params.localPcPort,
      pcCertFingerprint: params.pcCertFingerprint
    });
    this.tunnel = tunnel;
    this.timer = setTimeout(() => {
      if (this.tunnel === tunnel) this.stop();
    }, remaining);
    // タイマーだけでアプリの終了を止めない
    this.timer.unref?.();
    tunnel.start();
    return true;
  }

  /**
   * 少し待ってから待機を止める。ペアリング成功の返事は、この中継を通ってスマホへ戻るので、
   * 成功した瞬間に止めると返事が届かない。待つ間に新しい QR が出たら、そちらは止めない。
   */
  stopSoon(delayMs: number = PAIRING_RELAY_STOP_GRACE_MS): void {
    const tunnel = this.tunnel;
    if (!tunnel) return;
    if (this.timer) clearTimeout(this.timer);
    this.timer = setTimeout(() => {
      if (this.tunnel === tunnel) this.stop();
    }, delayMs);
    this.timer.unref?.();
  }

  /** 待機を止める（待機していなければ何もしない） */
  stop(): void {
    if (this.timer) {
      clearTimeout(this.timer);
      this.timer = null;
    }
    const tunnel = this.tunnel;
    this.tunnel = null;
    if (tunnel) {
      try {
        tunnel.stop();
      } catch {
        // 停止時のエラーは無視
      }
    }
  }
}

