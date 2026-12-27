/**
 * 発表モード中は PC に通知を出さないための状態。
 * スマホは発表の画面を開いている間 `presentation_state` を 1 分ごとに送り、閉じたら active=false を送る。
 * 接続が切れたりアプリが落ちたりして「終わり」が届かなくても、期限が過ぎれば通知は自動で戻る。
 */

/** 最後の知らせからこの時間が過ぎたら、発表は終わったとみなす（スマホの再送間隔 1 分の 3 回分） */
export const PRESENTATION_QUIET_TTL_MS = 180_000;

export class PresentationQuiet {
  private readonly expiresAt = new Map<string, number>();

  constructor(private readonly now: () => number = Date.now) {}

  update(deviceId: string, active: boolean): void {
    if (active) {
      this.expiresAt.set(deviceId, this.now() + PRESENTATION_QUIET_TTL_MS);
    } else {
      this.expiresAt.delete(deviceId);
    }
  }

  /** どれか 1 台でも発表中なら true */
  isQuiet(): boolean {
    const now = this.now();
    for (const [deviceId, expires] of this.expiresAt) {
      if (expires > now) return true;
      this.expiresAt.delete(deviceId);
    }
    return false;
  }
}
