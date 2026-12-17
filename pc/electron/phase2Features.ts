import type {
  DeviceStatusMessage,
  NotificationPostedMessage,
  NotificationRemovedMessage
} from './protocol';
import type {
  AppSettings,
  DeviceStatusSnapshot,
  MirroredNotificationItem
} from './types';

export const LOW_BATTERY_THRESHOLD = 20;
export const LOW_BATTERY_RESET_THRESHOLD = 25;
export const MAX_MIRRORED_NOTIFICATIONS = 50;

export interface LowBatteryHooks {
  getSettings: () => AppSettings;
  notify: (title: string, body: string) => void;
  now?: () => number;
  /** 複数端末のとき、通知にどの端末かを添えるための名前 */
  getDeviceName?: () => string | null | undefined;
}

/**
 * スマホ電池残量・充電状態の保持と、非充電時 20% 以下での1回限り低バッテリー通知を管理する。
 * 25% 以上への回復または充電開始で再通知フラグをリセットする。
 */
export class LowBatteryMonitor {
  private readonly hooks: LowBatteryHooks;
  private readonly now: () => number;
  private status: DeviceStatusSnapshot | null = null;
  private notifiedLow = false;

  constructor(hooks: LowBatteryHooks) {
    this.hooks = hooks;
    this.now = hooks.now ?? (() => Date.now());
  }

  getStatus(): DeviceStatusSnapshot | null {
    return this.status ? { ...this.status } : null;
  }

  isNotifiedLow(): boolean {
    return this.notifiedLow;
  }

  clearStatus(): void {
    this.status = null;
    this.notifiedLow = false;
  }

  update(msg: DeviceStatusMessage): { notified: boolean; status: DeviceStatusSnapshot } {
    const level = Math.max(0, Math.min(100, Math.round(msg.batteryLevel)));
    const snapshot: DeviceStatusSnapshot = {
      batteryLevel: level,
      isCharging: Boolean(msg.isCharging),
      updatedAt: typeof msg.ts === 'number' && Number.isFinite(msg.ts) ? msg.ts : this.now()
    };
    this.status = snapshot;

    // 充電開始または 25% 以上への回復で再通知を許可
    if (snapshot.isCharging || snapshot.batteryLevel >= LOW_BATTERY_RESET_THRESHOLD) {
      this.notifiedLow = false;
      return { notified: false, status: { ...snapshot } };
    }

    const settings = this.hooks.getSettings();
    if (
      settings.lowBatteryNotifyEnabled &&
      !snapshot.isCharging &&
      snapshot.batteryLevel <= LOW_BATTERY_THRESHOLD &&
      !this.notifiedLow
    ) {
      this.notifiedLow = true;
      const name = this.hooks.getDeviceName?.();
      this.hooks.notify(
        'LinkFlow: スマホのバッテリー低下',
        `${name ? `${name} の` : 'スマートフォンの'}電池残量が ${snapshot.batteryLevel}% になりました。充電をおすすめします。`
      );
      return { notified: true, status: { ...snapshot } };
    }

    return { notified: false, status: { ...snapshot } };
  }
}

/**
 * トレイツールチップ文字列を生成する。
 */
export function formatTrayTooltip(
  deviceName: string | null | undefined,
  status: DeviceStatusSnapshot | null
): string {
  if (!status) {
    return 'LinkFlow - PC & Android ワイヤレス連携';
  }
  const namePart = deviceName ? `${deviceName} ` : '';
  const chargingPart = status.isCharging ? ' 充電中' : '';
  return `LinkFlow - ${namePart}(電池: ${status.batteryLevel}%${chargingPart})`;
}

export interface NotificationMirrorHooks {
  getSettings: () => AppSettings;
  copyOtp: (otpCode: string) => void;
  notify: (title: string, body: string) => void;
}

/**
 * Android 通知ミラーリングの履歴管理（最新50件）、プライバシーモードマスク、OTP 自動コピーを管理する。
 */
export class NotificationMirrorManager {
  private readonly hooks: NotificationMirrorHooks;
  private notifications: MirroredNotificationItem[] = [];

  constructor(hooks: NotificationMirrorHooks) {
    this.hooks = hooks;
  }

  getNotifications(): MirroredNotificationItem[] {
    return [...this.notifications];
  }

  clearAll(): void {
    this.notifications = [];
  }

  /** 指定した端末の通知だけを消す（その端末のペアリング解除時） */
  clearDevice(deviceId: string): void {
    this.notifications = this.notifications.filter((item) => (item.deviceId ?? '') !== deviceId);
  }

  /**
   * 通知を消す。複数端末では (deviceId, key) で区別する。
   * deviceId を省略すると、キーが一致する通知を端末に関係なく消す（後方互換）。
   */
  dismiss(key: string, deviceId?: string): boolean {
    const prevLen = this.notifications.length;
    this.notifications = this.notifications.filter(
      (item) => !(item.key === key && (deviceId === undefined || (item.deviceId ?? '') === deviceId))
    );
    return this.notifications.length !== prevLen;
  }

  handleRemoved(msg: NotificationRemovedMessage, deviceId?: string): boolean {
    return this.dismiss(msg.key, deviceId ?? '');
  }

  /**
   * 通知を受け取る。複数端末では (deviceId, key) の組で同じ通知かどうかを決める
   * （別の端末が同じキーの通知を出しても上書きし合わない）。
   */
  handlePosted(
    msg: NotificationPostedMessage,
    deviceId?: string,
    deviceName?: string
  ): {
    accepted: boolean;
    copiedOtp: string | null;
    masked: boolean;
  } {
    const settings = this.hooks.getSettings();
    if (!settings.notificationMirrorEnabled) {
      return { accepted: false, copiedOtp: null, masked: settings.privacyMode };
    }

    const item: MirroredNotificationItem = {
      ...(deviceId !== undefined ? { deviceId } : {}),
      ...(deviceName ? { deviceName } : {}),
      key: msg.key,
      packageName: msg.packageName,
      appName: msg.appName,
      title: msg.title,
      text: msg.text,
      otpCode: msg.otpCode ?? null,
      canReply: Boolean(msg.canReply),
      postedAt: typeof msg.postedAt === 'number' ? msg.postedAt : Date.now()
    };

    this.notifications = [
      item,
      ...this.notifications.filter(
        (existing) => !(existing.key === item.key && (existing.deviceId ?? '') === (item.deviceId ?? ''))
      )
    ].slice(0, MAX_MIRRORED_NOTIFICATIONS);

    let copiedOtp: string | null = null;

    if (settings.privacyMode) {
      this.hooks.notify('LinkFlow', '[プライバシーモード] 新しい通知があります');
      if (settings.autoCopyOtp && item.otpCode) {
        this.hooks.copyOtp(item.otpCode);
        copiedOtp = item.otpCode;
        this.hooks.notify(
          'LinkFlow',
          '認証コードをクリップボードにコピーしました（コード非表示）'
        );
      }
      return { accepted: true, copiedOtp, masked: true };
    }

    if (settings.autoCopyOtp && item.otpCode) {
      this.hooks.copyOtp(item.otpCode);
      copiedOtp = item.otpCode;
    }

    const title = item.title ? `${item.appName}: ${item.title}` : item.appName;
    const body = copiedOtp
      ? `${item.text}\n（認証コード ${copiedOtp} をクリップボードにコピー済み）`
      : item.text;
    this.hooks.notify(title, body);

    return { accepted: true, copiedOtp, masked: false };
  }
}
