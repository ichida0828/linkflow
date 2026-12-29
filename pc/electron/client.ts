import crypto from 'node:crypto';
import fs from 'node:fs';
import https from 'node:https';
import type { Duplex } from 'node:stream';
import tls from 'node:tls';
import {
  CLIPBOARD_IMAGE_MAX_BYTES,
  CLIPBOARD_TEXT_MAX_BYTES,
  hashClipboardBuffer,
  hashClipboardText,
  isValidCameraScanMode,
  isValidCertFingerprint,
  isValidHttpUrl,
  isValidPhoneControl,
  type CameraScanMode,
  type CameraScanRequest,
  type CameraScanResponse,
  type ClipboardResponse,
  type ClipboardTextRequest,
  type FindPhoneAction,
  type FindPhoneRequest,
  type FindPhoneResponse,
  type HealthResponse,
  type KnockRequest,
  type KnockResponse,
  type NotificationReplyRequest,
  type NotificationReplyResponse,
  type OpenUrlResponse,
  type PhoneControlCommand,
  type PhoneControlResponse,
  type PhoneScreenControlAction,
  type PhoneScreenControlRequest,
  type PhoneScreenControlResponse,
  type RecentPhotosResponse,
  type ScreenQuality,
  type TransferKind,
  type UploadResponse
} from './protocol';
import { computeCertFingerprintFromDer, constantTimeEqual } from './security';
import { transferActivity } from './transferActivity';

export const RELAY_VIRTUAL_HOST = '__relay__';

export type RelayHttpRequester = (params: {
  method: 'GET' | 'POST';
  path: string;
  headers?: Record<string, string>;
  body?: Buffer;
}) => Promise<{ statusCode: number; headers: Record<string, string>; body: Buffer }>;

export class CertificatePinningError extends Error {
  constructor(message: string) {
    super(message);
    this.name = 'CertificatePinningError';
  }
}

export class HttpStatusError extends Error {
  readonly statusCode: number;
  readonly body: string;

  constructor(statusCode: number, body: string) {
    super(`HTTP エラー (${statusCode}): ${body}`);
    this.name = 'HttpStatusError';
    this.statusCode = statusCode;
    this.body = body;
  }
}

export interface AndroidClientOptions {
  expectedCertFingerprint: string;
  authToken?: string;
  timeoutMs?: number;
}

export interface UploadFileInput {
  filePath?: string;
  buffer?: Buffer;
  fileName: string;
  mimeType: string;
  kind: TransferKind;
  transferId?: string;
}

/**
 * 自己署名 TLS + SHA-256 証明書ピンニングを行う Android (:51821) 向け HTTPS クライアント。
 */
export class AndroidHttpsClient {
  private expectedCertFingerprint: string;
  private authToken: string | undefined;
  private readonly timeoutMs: number;
  private pinnedAgent: https.Agent | null = null;
  private relayRequester: RelayHttpRequester | null = null;

  constructor(options: AndroidClientOptions) {
    if (!isValidCertFingerprint(options.expectedCertFingerprint)) {
      throw new Error('Android 証明書フィンガープリントの形式が不正です（64桁小文字 hex が必要）。');
    }
    this.expectedCertFingerprint = options.expectedCertFingerprint;
    this.authToken = options.authToken;
    this.timeoutMs = options.timeoutMs ?? 15000;
  }

  setRelayRequester(requester: RelayHttpRequester | null): void {
    this.relayRequester = requester;
  }

  updateCredentials(expectedCertFingerprint: string, authToken?: string): void {
    if (!isValidCertFingerprint(expectedCertFingerprint)) {
      throw new Error('Android 証明書フィンガープリントの形式が不正です。');
    }
    if (this.expectedCertFingerprint !== expectedCertFingerprint) {
      this.destroy();
    }
    this.expectedCertFingerprint = expectedCertFingerprint;
    this.authToken = authToken;
  }

  destroy(): void {
    if (this.pinnedAgent) {
      this.pinnedAgent.destroy();
      this.pinnedAgent = null;
    }
  }

  /**
   * TLS ハンドシェイク完了後にピア証明書の DER SHA-256 フィンガープリントを厳格検証する共有 Agent。
   * Keep-Alive でソケットを再利用し、サムネイル連続取得時の RSA-2048 ハンドシェイク負荷を抑える。
   */
  private getOrCreatePinnedAgent(): https.Agent {
    if (this.pinnedAgent) {
      return this.pinnedAgent;
    }
    const expectedFp = this.expectedCertFingerprint;
    const timeoutMs = this.timeoutMs;

    class PinnedHttpsAgent extends https.Agent {
      override createConnection(
        options: https.RequestOptions,
        oncreate?: (err: Error | null, stream: Duplex) => void
      ): Duplex | null | undefined {
        const host = typeof options.host === 'string' ? options.host : '127.0.0.1';
        const port = typeof options.port === 'number' ? options.port : Number(options.port ?? 51821);

        const socket = tls.connect({
          host,
          port,
          rejectUnauthorized: false,
          servername: undefined
        });

        let settled = false;
        const finish = (err: Error | null, s?: tls.TLSSocket) => {
          if (settled) return;
          settled = true;
          if (oncreate) {
            oncreate(err, (s ?? socket) as Duplex);
          }
        };

        socket.setTimeout(timeoutMs, () => {
          const err = new Error(`TLS 接続がタイムアウトしました (${host}:${port})`);
          socket.destroy(err);
          finish(err);
        });

        socket.once('error', (err) => {
          finish(err);
        });

        socket.once('secureConnect', () => {
          try {
            const peerCert = socket.getPeerCertificate(true);
            if (!peerCert || !peerCert.raw || peerCert.raw.length === 0) {
              const err = new CertificatePinningError('相手証明書の DER データを取得できませんでした。');
              socket.destroy(err);
              finish(err);
              return;
            }
            const actualFp = computeCertFingerprintFromDer(Buffer.from(peerCert.raw));
            if (!constantTimeEqual(actualFp, expectedFp)) {
              const err = new CertificatePinningError(
                `証明書フィンガープリント不一致: 期待=${expectedFp}, 実際=${actualFp}`
              );
              socket.destroy(err);
              finish(err);
              return;
            }
            // Keep-Alive プール上のソケットがプロセス/テスト終了を妨げないようにしつつ通常タイムアウト解除
            socket.setTimeout(0);
            socket.unref?.();
            finish(null, socket);
          } catch (e) {
            const err = e instanceof Error ? e : new Error(String(e));
            socket.destroy(err);
            finish(err);
          }
        });

        return undefined;
      }
    }

    const agent = new PinnedHttpsAgent({
      keepAlive: true,
      maxSockets: 4,
      maxFreeSockets: 4,
      keepAliveMsecs: 10_000
    });
    this.pinnedAgent = agent;
    return agent;
  }

  private requestRaw(
    host: string,
    port: number,
    method: 'GET' | 'POST',
    reqPath: string,
    headers: Record<string, string>,
    body?: Buffer,
    requireAuth = true
  ): Promise<{ statusCode: number; headers: Record<string, string | string[] | undefined>; body: Buffer }> {
    const finalHeaders: Record<string, string> = { ...headers };
    if (requireAuth) {
      if (!this.authToken) {
        return Promise.reject(new Error('authToken が設定されていません。'));
      }
      finalHeaders['Authorization'] = `Bearer ${this.authToken}`;
    }
    if (body && finalHeaders['Content-Length'] === undefined) {
      finalHeaders['Content-Length'] = String(body.length);
    }

    if (host === RELAY_VIRTUAL_HOST) {
      if (!this.relayRequester) {
        return Promise.reject(new Error('クラウド中継クライアントが接続されていません。'));
      }
      return this.relayRequester({
        method,
        path: reqPath,
        headers: finalHeaders,
        body
      });
    }

    return new Promise((resolve, reject) => {
      const agent = this.getOrCreatePinnedAgent();
      const req = https.request(
        {
          host,
          port,
          method,
          path: reqPath,
          headers: finalHeaders,
          agent,
          timeout: this.timeoutMs
        },
        (res) => {
          const chunks: Buffer[] = [];
          res.on('data', (chunk: Buffer | string) => {
            chunks.push(typeof chunk === 'string' ? Buffer.from(chunk) : chunk);
          });
          res.on('end', () => {
            resolve({
              statusCode: res.statusCode ?? 0,
              headers: res.headers,
              body: Buffer.concat(chunks)
            });
          });
        }
      );

      req.on('timeout', () => {
        req.destroy(new Error(`HTTPS リクエストがタイムアウトしました (${method} ${reqPath})`));
      });

      req.on('error', (err) => {
        reject(err);
      });

      if (body && body.length > 0) {
        req.write(body);
      }
      req.end();
    });
  }

  private async requestJson<T>(
    host: string,
    port: number,
    method: 'GET' | 'POST',
    reqPath: string,
    payload?: unknown,
    requireAuth = true
  ): Promise<T> {
    const body = payload !== undefined ? Buffer.from(JSON.stringify(payload), 'utf8') : undefined;
    const headers: Record<string, string> = {};
    if (body) {
      headers['Content-Type'] = 'application/json; charset=utf-8';
    }
    const res = await this.requestRaw(host, port, method, reqPath, headers, body, requireAuth);
    const text = res.body.toString('utf8');
    if (res.statusCode < 200 || res.statusCode >= 300) {
      throw new HttpStatusError(res.statusCode, text);
    }
    return JSON.parse(text) as T;
  }

  /** GET /api/health（無認証・証明書ピンニングは実施） */
  async health(host: string, port: number): Promise<HealthResponse> {
    return this.requestJson<HealthResponse>(host, port, 'GET', '/api/health', undefined, false);
  }

  /** POST /api/knock */
  async knock(host: string, port: number, pcHosts: string[], pcPort: number): Promise<KnockResponse> {
    const payload: KnockRequest = { pcHosts, pcPort };
    return this.requestJson<KnockResponse>(host, port, 'POST', '/api/knock', payload, true);
  }

  /** POST /api/upload */
  uploadFile(host: string, port: number, input: UploadFileInput): Promise<UploadResponse> {
    return transferActivity.run(() => this.sendUpload(host, port, input));
  }

  private async sendUpload(host: string, port: number, input: UploadFileInput): Promise<UploadResponse> {
    const data = input.buffer ?? (input.filePath ? await fs.promises.readFile(input.filePath) : undefined);
    if (!data) {
      throw new Error('送信するファイルデータまたはパスが指定されていません。');
    }

    const transferId = input.transferId ?? crypto.randomUUID();
    const headers: Record<string, string> = {
      'Content-Type': 'application/octet-stream',
      'X-Transfer-Id': transferId,
      'X-File-Name': encodeURIComponent(input.fileName),
      'X-Mime-Type': input.mimeType || 'application/octet-stream',
      'X-Transfer-Kind': input.kind,
      'X-File-Size': String(data.length)
    };

    const res = await this.requestRaw(host, port, 'POST', '/api/upload', headers, data, true);
    const text = res.body.toString('utf8');
    if (res.statusCode < 200 || res.statusCode >= 300) {
      throw new HttpStatusError(res.statusCode, text);
    }
    return JSON.parse(text) as UploadResponse;
  }

  /** POST /api/upload（メモリ上のバッファ送信ショートカット） */
  async uploadBuffer(
    host: string,
    port: number,
    input: Omit<UploadFileInput, 'filePath'> & { buffer: Buffer }
  ): Promise<UploadResponse> {
    return this.uploadFile(host, port, input);
  }

  /** POST /api/open-url */
  async openUrl(host: string, port: number, url: string): Promise<OpenUrlResponse> {
    if (!isValidHttpUrl(url)) {
      throw new Error('http:// または https:// の有効な URL のみ送信できます。');
    }
    return this.requestJson<OpenUrlResponse>(host, port, 'POST', '/api/open-url', { url }, true);
  }

  /** GET /api/photos/recent?limit=... */
  async fetchRecentPhotos(host: string, port: number, limit = 24): Promise<RecentPhotosResponse> {
    const safeLimit = Math.max(1, Math.min(100, Math.floor(limit)));
    return this.requestJson<RecentPhotosResponse>(
      host,
      port,
      'GET',
      `/api/photos/recent?limit=${safeLimit}`,
      undefined,
      true
    );
  }

  /** GET /api/photos/:id/thumb */
  async fetchPhotoThumb(
    host: string,
    port: number,
    photoId: string
  ): Promise<{ buffer: Buffer; contentType: string }> {
    const encodedId = encodeURIComponent(photoId);
    const res = await this.requestRaw(host, port, 'GET', `/api/photos/${encodedId}/thumb`, {}, undefined, true);
    if (res.statusCode < 200 || res.statusCode >= 300) {
      throw new HttpStatusError(res.statusCode, res.body.toString('utf8'));
    }
    const contentType = String(res.headers['content-type'] ?? 'image/jpeg');
    return { buffer: res.body, contentType };
  }

  /** GET /api/photos/:id/full */
  async fetchPhotoFull(
    host: string,
    port: number,
    photoId: string
  ): Promise<{ buffer: Buffer; contentType: string }> {
    const encodedId = encodeURIComponent(photoId);
    const res = await transferActivity.run(() =>
      this.requestRaw(host, port, 'GET', `/api/photos/${encodedId}/full`, {}, undefined, true)
    );
    if (res.statusCode < 200 || res.statusCode >= 300) {
      throw new HttpStatusError(res.statusCode, res.body.toString('utf8'));
    }
    const contentType = String(res.headers['content-type'] ?? 'application/octet-stream');
    return { buffer: res.body, contentType };
  }

  /** Phase 2: POST /api/clipboard（テキスト送信） */
  async pushClipboardText(
    host: string,
    port: number,
    text: string,
    hash = hashClipboardText(text)
  ): Promise<ClipboardResponse> {
    if (Buffer.byteLength(text, 'utf8') > CLIPBOARD_TEXT_MAX_BYTES) {
      throw new Error('クリップボードテキストが上限（256KB）を超えています。');
    }
    const payload: ClipboardTextRequest = {
      kind: 'text',
      text,
      hash,
      origin: 'pc'
    };
    return this.requestJson<ClipboardResponse>(host, port, 'POST', '/api/clipboard', payload, true);
  }

  /** Phase 2: POST /api/clipboard（PNG 画像バイナリ送信） */
  async pushClipboardImage(
    host: string,
    port: number,
    pngBuffer: Buffer,
    hash = hashClipboardBuffer(pngBuffer)
  ): Promise<ClipboardResponse> {
    if (pngBuffer.length === 0 || pngBuffer.length > CLIPBOARD_IMAGE_MAX_BYTES) {
      throw new Error('クリップボード画像が空または上限（8MB）を超えています。');
    }
    const headers: Record<string, string> = {
      'Content-Type': 'image/png',
      'X-Clipboard-Hash': hash,
      'X-Clipboard-Origin': 'pc'
    };
    const res = await this.requestRaw(host, port, 'POST', '/api/clipboard', headers, pngBuffer, true);
    const text = res.body.toString('utf8');
    if (res.statusCode < 200 || res.statusCode >= 300) {
      throw new HttpStatusError(res.statusCode, text);
    }
    return JSON.parse(text) as ClipboardResponse;
  }

  /** Phase 2: POST /api/notifications/reply */
  async replyNotification(
    host: string,
    port: number,
    key: string,
    text: string
  ): Promise<NotificationReplyResponse> {
    const payload: NotificationReplyRequest = { key, text };
    return this.requestJson<NotificationReplyResponse>(
      host,
      port,
      'POST',
      '/api/notifications/reply',
      payload,
      true
    );
  }

  /** Phase 2: POST /api/find-phone */
  async findPhone(host: string, port: number, action: FindPhoneAction): Promise<FindPhoneResponse> {
    const payload: FindPhoneRequest = { action };
    return this.requestJson<FindPhoneResponse>(host, port, 'POST', '/api/find-phone', payload, true);
  }

  /** Phase 3: POST /api/screen/phone/control */
  async controlPhoneScreen(
    host: string,
    port: number,
    action: PhoneScreenControlAction,
    quality: ScreenQuality = 'normal'
  ): Promise<PhoneScreenControlResponse> {
    const payload: PhoneScreenControlRequest = {
      type: 'phone_screen_control',
      action,
      quality
    };
    return this.requestJson<PhoneScreenControlResponse>(
      host,
      port,
      'POST',
      '/api/screen/phone/control',
      payload,
      true
    );
  }

  /** Phase 3: POST /api/screen/phone/control-input */
  async sendPhoneControlInput(
    host: string,
    port: number,
    command: PhoneControlCommand
  ): Promise<PhoneControlResponse> {
    if (!isValidPhoneControl(command)) {
      throw new Error('スマホ操作コマンドの形式が不正です。');
    }
    const payload: PhoneControlCommand = {
      ...command,
      type: 'phone_control'
    };
    return this.requestJson<PhoneControlResponse>(
      host,
      port,
      'POST',
      '/api/screen/phone/control-input',
      payload,
      true
    );
  }

  /** Phase 4: POST /api/camera/scan */
  async requestCameraScan(
    host: string,
    port: number,
    requestId: string,
    mode: CameraScanMode
  ): Promise<CameraScanResponse> {
    if (typeof requestId !== 'string' || !requestId.trim()) {
      throw new Error('カメラ撮影リクエストの requestId が空です。');
    }
    if (!isValidCameraScanMode(mode)) {
      throw new Error('カメラ撮影モードの指定が不正です。');
    }
    const payload: CameraScanRequest = {
      type: 'camera_scan_request',
      requestId: requestId.trim(),
      mode
    };
    return this.requestJson<CameraScanResponse>(
      host,
      port,
      'POST',
      '/api/camera/scan',
      payload,
      true
    );
  }
}
