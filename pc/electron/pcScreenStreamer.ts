import { packScreenFrame, type ScreenQuality } from './protocol';

export interface CapturedScreenFrame {
  width: number;
  height: number;
  jpegBuffer: Buffer;
}

export interface ScreenCaptureOptions {
  maxWidth: number;
  maxHeight: number;
  jpegQuality: number;
}

export type ScreenCaptureProvider = (
  options: ScreenCaptureOptions
) => Promise<CapturedScreenFrame | null>;

export interface ScreenQualityPreset {
  maxWidth: number;
  maxHeight: number;
  jpegQuality: number;
  intervalMs: number;
}

export const SCREEN_QUALITY_PRESETS: Record<ScreenQuality, ScreenQualityPreset> = {
  normal: {
    maxWidth: 1280,
    maxHeight: 720,
    jpegQuality: 75,
    intervalMs: 100
  },
  low: {
    maxWidth: 720,
    maxHeight: 405,
    jpegQuality: 55,
    intervalMs: 180
  }
};

interface ElectronDesktopCapturerLike {
  getSources(options: {
    types: Array<'screen' | 'window'>;
    thumbnailSize?: { width: number; height: number };
  }): Promise<
    Array<{
      thumbnail: {
        isEmpty(): boolean;
        getSize(): { width: number; height: number };
        toJPEG(quality: number): Buffer;
      };
    }>
  >;
}

/**
 * Electron の desktopCapturer を用いた既定の画面キャプチャプロバイダ。
 * Node / Vitest 環境など Electron 外では null を返す。
 */
export const defaultElectronScreenCaptureProvider: ScreenCaptureProvider = async ({
  maxWidth,
  maxHeight,
  jpegQuality
}) => {
  try {
    if (!process.versions?.electron) return null;
    // eslint-disable-next-line @typescript-eslint/no-var-requires
    const electron = require('electron') as { desktopCapturer?: ElectronDesktopCapturerLike };
    const desktopCapturer = electron?.desktopCapturer;
    if (!desktopCapturer) return null;

    const sources = await desktopCapturer.getSources({
      types: ['screen'],
      thumbnailSize: { width: maxWidth, height: maxHeight }
    });
    const primary = sources[0];
    if (!primary || primary.thumbnail.isEmpty()) return null;

    const size = primary.thumbnail.getSize();
    const jpegBuffer = primary.thumbnail.toJPEG(jpegQuality);
    if (!jpegBuffer || jpegBuffer.length === 0 || size.width <= 0 || size.height <= 0) {
      return null;
    }

    return {
      width: size.width,
      height: size.height,
      jpegBuffer
    };
  } catch {
    return null;
  }
};

export interface PcScreenStreamerOptions {
  captureProvider?: ScreenCaptureProvider;
  onFrame?: (
    packedFrame: Buffer,
    meta: { width: number; height: number; quality: ScreenQuality }
  ) => void;
  initialQuality?: ScreenQuality;
}

/**
 * PC 画面を適応的 JPEG フレームとして配信するストリーマー。
 * 購読クライアント数が 0 の間はタイマーを完全停止し CPU 負荷をゼロに保つ。
 */
export class PcScreenStreamer {
  private readonly captureProvider: ScreenCaptureProvider;
  private onFrameListener:
    | ((packedFrame: Buffer, meta: { width: number; height: number; quality: ScreenQuality }) => void)
    | undefined;
  private quality: ScreenQuality;
  private subscriberCount = 0;
  private running = false;
  private timer: NodeJS.Timeout | null = null;
  private captureInFlight = false;
  private generation = 0;

  constructor(options: PcScreenStreamerOptions = {}) {
    this.captureProvider = options.captureProvider ?? defaultElectronScreenCaptureProvider;
    this.onFrameListener = options.onFrame;
    this.quality = options.initialQuality ?? 'normal';
  }

  setFrameListener(
    listener: (
      packedFrame: Buffer,
      meta: { width: number; height: number; quality: ScreenQuality }
    ) => void
  ): void {
    this.onFrameListener = listener;
  }

  getQuality(): ScreenQuality {
    return this.quality;
  }

  getSubscriberCount(): number {
    return this.subscriberCount;
  }

  isRunning(): boolean {
    return this.running;
  }

  /**
   * 配信画質を切り替える。稼働中であれば新しい間隔で即座に再スケジュールする。
   */
  setQuality(quality: ScreenQuality): void {
    if (quality !== 'normal' && quality !== 'low') return;
    if (this.quality === quality) return;
    this.quality = quality;
    if (this.running) {
      this.clearTimer();
      this.scheduleNext(0);
    }
  }

  /**
   * 購読中の Android クライアント数を更新し、0 件なら即座に完全停止する。
   */
  setSubscriberCount(count: number): void {
    const normalized = Math.max(0, Math.floor(count));
    this.subscriberCount = normalized;
    if (normalized === 0) {
      this.stop();
    } else if (!this.running) {
      this.start();
    }
  }

  /**
   * 単発フレームを取得する（REST GET /api/screen/pc/frame 用）。
   */
  async captureSingleFrame(quality: ScreenQuality = this.quality): Promise<CapturedScreenFrame | null> {
    const preset = SCREEN_QUALITY_PRESETS[quality] ?? SCREEN_QUALITY_PRESETS.normal;
    return this.captureProvider({
      maxWidth: preset.maxWidth,
      maxHeight: preset.maxHeight,
      jpegQuality: preset.jpegQuality
    });
  }

  private start(): void {
    if (this.running || this.subscriberCount <= 0) return;
    this.running = true;
    this.generation += 1;
    this.scheduleNext(0);
  }

  stop(): void {
    this.running = false;
    this.generation += 1;
    this.clearTimer();
  }

  private clearTimer(): void {
    if (this.timer) {
      clearTimeout(this.timer);
      this.timer = null;
    }
  }

  private scheduleNext(delayMs: number): void {
    if (!this.running || this.subscriberCount <= 0) return;
    this.clearTimer();
    const myGen = this.generation;
    this.timer = setTimeout(() => {
      this.timer = null;
      void this.tick(myGen);
    }, delayMs);
  }

  private async tick(myGen: number): Promise<void> {
    if (!this.running || this.subscriberCount <= 0 || myGen !== this.generation) {
      return;
    }

    if (this.captureInFlight) {
      const preset = SCREEN_QUALITY_PRESETS[this.quality];
      this.scheduleNext(preset.intervalMs);
      return;
    }

    this.captureInFlight = true;
    const startedAt = Date.now();
    const currentQuality = this.quality;
    const preset = SCREEN_QUALITY_PRESETS[currentQuality];

    try {
      const frame = await this.captureProvider({
        maxWidth: preset.maxWidth,
        maxHeight: preset.maxHeight,
        jpegQuality: preset.jpegQuality
      });
      if (this.running && this.subscriberCount > 0 && myGen === this.generation && frame) {
        const packed = packScreenFrame(frame.width, frame.height, frame.jpegBuffer);
        this.onFrameListener?.(packed, {
          width: frame.width,
          height: frame.height,
          quality: currentQuality
        });
      }
    } catch {
      // 単発キャプチャ失敗時は次の周期で再試行する
    } finally {
      this.captureInFlight = false;
      if (this.running && this.subscriberCount > 0 && myGen === this.generation) {
        const elapsed = Date.now() - startedAt;
        const delayMs = Math.max(16, SCREEN_QUALITY_PRESETS[this.quality].intervalMs - elapsed);
        this.scheduleNext(delayMs);
      }
    }
  }
}
