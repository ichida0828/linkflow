/**
 * ファイルを送受信している数。更新で再起動してよいかの判断に使う。
 */
export class TransferActivity {
  private count = 0;

  /** 処理が終わる（失敗も含む）まで「送受信中」として数える */
  async run<T>(task: () => Promise<T>): Promise<T> {
    this.count++;
    try {
      return await task();
    } finally {
      this.count--;
    }
  }

  isBusy(): boolean {
    return this.count > 0;
  }
}

/** アプリ全体で 1 つだけ使う */
export const transferActivity = new TransferActivity();
