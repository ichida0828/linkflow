import crypto from 'node:crypto';
import http from 'node:http';
import https from 'node:https';
import type { Duplex } from 'node:stream';
import tls from 'node:tls';
import { WebSocket, type RawData } from 'ws';
import { isValidCertFingerprint, isValidHttpUrl, type ScreenQuality } from './protocol';
import {
  deriveRelayCredentials,
  packRelayChunkFrame,
  packRelayFrame,
  packRelayJsonFrame,
  RELAY_FRAME_TYPES,
  RELAY_HELLO_PACKET_BYTES,
  RELAY_HELLO_TYPE,
  RELAY_HTTP_CHUNK_MAX_BYTES,
  RELAY_ROLE_PC,
  RelaySession,
  unpackRelayChunkPayload,
  unpackRelayFrame
} from './relayCrypto';
import { computeCertFingerprintFromDer, constantTimeEqual } from './security';

export type RelayConnectionState =
  | 'disabled'
  | 'idle'
  | 'connecting'
  | 'waiting_peer'
  | 'connected'
  | 'error';

export interface RelayScreenControlMessage {
  action: 'start' | 'stop' | 'quality';
  quality?: ScreenQuality;
}

export interface RelayHttpRequestParams {
  method: 'GET' | 'POST';
  path: string;
  headers?: Record<string, string>;
  body?: Buffer;
  timeoutMs?: number;
}

export interface RelayHttpResponseResult {
  statusCode: number;
  headers: Record<string, string>;
  body: Buffer;
}

export interface RelayTunnelClientOptions {
  relayUrl: string;
  authToken: string;
  localPcPort: number | (() => number);
  pcCertFingerprint: string | (() => string);
  requestTimeoutMs?: number;
  pingIntervalMs?: number;
  initialBackoffMs?: number;
  maxBackoffMs?: number;
  maxInboundBodyBytes?: number;
  maxOutboundResponseBytes?: number;
  onStateChange?: (state: RelayConnectionState, error: string | null) => void;
  onPeerOnlineChange?: (peerOnline: boolean) => void;
  onWsJson?: (rawText: string) => void;
  onPcScreenControl?: (ctrl: RelayScreenControlMessage) => void;
}

interface PendingOutboundHttp {
  resolve: (res: RelayHttpResponseResult) => void;
  reject: (err: Error) => void;
  timer: NodeJS.Timeout;
  started: boolean;
  statusCode: number;
  headers: Record<string, string>;
  chunks: Buffer[];
  totalBytes: number;
}

interface PendingInboundHttp {
  id: string;
  method: 'GET' | 'POST';
  path: string;
  headers: Record<string, string>;
  chunks: Buffer[];
  totalBytes: number;
  timer: NodeJS.Timeout;
}

const DEFAULT_PING_INTERVAL_MS = 30_000;
const DEFAULT_INITIAL_BACKOFF_MS = 2_000;
const DEFAULT_MAX_BACKOFF_MS = 60_000;
const DEFAULT_REQUEST_TIMEOUT_MS = 30_000;
const DEFAULT_MAX_INBOUND_BODY_BYTES = 256 * 1024 * 1024;
const DEFAULT_MAX_OUTBOUND_RESPONSE_BYTES = 256 * 1024 * 1024;
const MAX_WS_BUFFERED_BYTES = 512 * 1024;

function rawDataToBuffer(rawData: RawData): Buffer {
  if (Buffer.isBuffer(rawData)) return rawData;
  if (Array.isArray(rawData)) return Buffer.concat(rawData);
  return Buffer.from(rawData);
}

/**
 * http(s)://... または ws(s)://... のリレー基底 URL を正規化し、
 * WebSocket 接続用 URL（/ws?room=<roomId>&role=pc）を組み立てる。
 */
export function buildRelayWsUrl(relayBaseUrl: string, roomId: string): string {
  const trimmed = relayBaseUrl.trim();
  const parsed = new URL(trimmed);
  if (parsed.protocol === 'http:') {
    parsed.protocol = 'ws:';
  } else if (parsed.protocol === 'https:') {
    parsed.protocol = 'wss:';
  } else if (parsed.protocol !== 'ws:' && parsed.protocol !== 'wss:') {
    throw new Error('リレーサーバー URL は http://, https://, ws://, wss:// のみ対応しています。');
  }

  const basePath = parsed.pathname.replace(/\/+$/, '');
  parsed.pathname = `${basePath}/ws`;
  parsed.search = `room=${encodeURIComponent(roomId)}&role=pc`;
  parsed.hash = '';
  return parsed.toString();
}

/**
 * 中継サーバーのヘルスチェック URL（<relayBaseUrl>/health）を組み立てる。
 */
export function buildRelayHealthUrl(relayBaseUrl: string): string {
  const trimmed = relayBaseUrl.trim();
  const parsed = new URL(trimmed);
  if (parsed.protocol === 'ws:') {
    parsed.protocol = 'http:';
  } else if (parsed.protocol === 'wss:') {
    parsed.protocol = 'https:';
  } else if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
    throw new Error('リレーサーバー URL は http:// または https:// である必要があります。');
  }
  const basePath = parsed.pathname.replace(/\/+$/, '');
  parsed.pathname = `${basePath}/health`;
  parsed.search = '';
  parsed.hash = '';
  return parsed.toString();
}

/**
 * 診断用: リレーサーバー GET /health へ疎通確認し、成否と応答時間を返す。
 */
export async function checkRelayHealth(
  relayBaseUrl: string,
  timeoutMs = 5000
): Promise<{ ok: boolean; latencyMs: number; detail: string }> {
  if (!isValidHttpUrl(relayBaseUrl)) {
    return { ok: false, latencyMs: 0, detail: 'リレーサーバー URL の形式が不正です。' };
  }

  const healthUrl = buildRelayHealthUrl(relayBaseUrl);
  const startedAt = Date.now();
  return new Promise((resolve) => {
    const parsed = new URL(healthUrl);
    const mod = parsed.protocol === 'https:' ? https : http;
    let settled = false;
    const finish = (ok: boolean, detail: string) => {
      if (settled) return;
      settled = true;
      resolve({ ok, latencyMs: Date.now() - startedAt, detail });
    };

    const req = mod.request(
      parsed,
      {
        method: 'GET',
        timeout: timeoutMs
      },
      (res) => {
        const chunks: Buffer[] = [];
        res.on('data', (c: Buffer | string) => {
          chunks.push(typeof c === 'string' ? Buffer.from(c) : c);
        });
        res.on('end', () => {
          const code = res.statusCode ?? 0;
          const bodyText = Buffer.concat(chunks).toString('utf8');
          if (code >= 200 && code < 300) {
            try {
              const json = JSON.parse(bodyText) as { ok?: boolean; service?: string };
              if (json.ok === true) {
                finish(true, `疎通 OK (${Date.now() - startedAt} ms)`);
                return;
              }
            } catch {
              // JSON でない場合も 2xx 以外の扱いに落とす
            }
            finish(false, `予期しない応答です (HTTP ${code})`);
            return;
          }
          finish(false, `HTTP ${code} エラー`);
        });
      }
    );

    req.on('timeout', () => {
      req.destroy(new Error('timeout'));
      finish(false, `タイムアウト (${timeoutMs} ms)`);
    });
    req.on('error', (err) => {
      finish(false, err instanceof Error ? err.message : String(err));
    });
    req.end();
  });
}

function flattenResponseHeaders(
  headers: http.IncomingHttpHeaders
): Record<string, string> {
  const out: Record<string, string> = {};
  for (const [k, v] of Object.entries(headers)) {
    if (v === undefined) continue;
    const lower = k.toLowerCase();
    if (lower === 'transfer-encoding' || lower === 'connection') continue;
    out[lower] = Array.isArray(v) ? v.join(', ') : String(v);
  }
  return out;
}

function sanitizeInboundHeaders(
  rawHeaders: unknown,
  bodyLength: number
): Record<string, string> {
  const out: Record<string, string> = {};
  if (rawHeaders && typeof rawHeaders === 'object' && !Array.isArray(rawHeaders)) {
    for (const [k, v] of Object.entries(rawHeaders as Record<string, unknown>)) {
      if (typeof v !== 'string') continue;
      const lower = k.toLowerCase();
      if (
        lower === 'host' ||
        lower === 'connection' ||
        lower === 'transfer-encoding' ||
        lower === 'content-length'
      ) {
        continue;
      }
      out[k] = v;
    }
  }
  out['Content-Length'] = String(bodyLength);
  return out;
}

/**
 * クラウド中継サーバー（WebSocket リレー）との E2E 暗号化トンネルを管理するクライアント。
 * - 指数バックオフ再接続（2s → 60s）
 * - 30 秒間隔 `'ping'` 送信（サーバー側 Hibernation auto-response `'pong'` で無課金維持）
 * - `WS_JSON` / `PC_SCREEN_CTRL` / `PC_SCREEN_FRAME` の送受信
 * - 双方向 HTTP 多重化（512 KiB チャンク分割）＋ PC 側 `https://127.0.0.1:<localPort>` への
 *   証明書ピンニング付きローカルループバック転送
 */
export class RelayTunnelClient {
  private readonly relayUrl: string;
  private readonly roomId: string;
  private readonly authProof: string;
  private readonly helloMacKey: Buffer;
  private readonly baseKey: Buffer;
  private readonly getLocalPcPort: () => number;
  private readonly getPcCertFingerprint: () => string;
  private readonly requestTimeoutMs: number;
  private readonly pingIntervalMs: number;
  private readonly initialBackoffMs: number;
  private readonly maxBackoffMs: number;
  private readonly maxInboundBodyBytes: number;
  private readonly maxOutboundResponseBytes: number;
  private readonly callbacks: Pick<
    RelayTunnelClientOptions,
    'onStateChange' | 'onPeerOnlineChange' | 'onWsJson' | 'onPcScreenControl'
  >;

  private ws: WebSocket | null = null;
  /** 現在の WebSocket 接続に紐づく E2E セッション（接続ごとに新しい nonce で作り直す） */
  private session: RelaySession | null = null;
  /** onPeerOnlineChange で最後に通知した値（= ハンドシェイク完了済みで通信可能か） */
  private reportedOnline = false;
  private pingTimer: NodeJS.Timeout | null = null;
  private reconnectTimer: NodeJS.Timeout | null = null;
  private backoffMs: number;
  private stopped = true;
  private peerOnline = false;
  private state: RelayConnectionState = 'idle';
  private lastError: string | null = null;

  private readonly pendingOutboundHttp = new Map<string, PendingOutboundHttp>();
  private readonly pendingInboundHttp = new Map<string, PendingInboundHttp>();

  constructor(options: RelayTunnelClientOptions) {
    this.relayUrl = options.relayUrl.trim();
    const creds = deriveRelayCredentials(options.authToken);
    this.roomId = creds.roomId;
    this.authProof = creds.authProof;
    this.helloMacKey = creds.helloMacKey;
    this.baseKey = creds.baseKey;

    this.getLocalPcPort =
      typeof options.localPcPort === 'function' ? options.localPcPort : () => options.localPcPort as number;
    this.getPcCertFingerprint =
      typeof options.pcCertFingerprint === 'function'
        ? options.pcCertFingerprint
        : () => options.pcCertFingerprint as string;

    this.requestTimeoutMs = options.requestTimeoutMs ?? DEFAULT_REQUEST_TIMEOUT_MS;
    this.pingIntervalMs = options.pingIntervalMs ?? DEFAULT_PING_INTERVAL_MS;
    this.initialBackoffMs = options.initialBackoffMs ?? DEFAULT_INITIAL_BACKOFF_MS;
    this.maxBackoffMs = options.maxBackoffMs ?? DEFAULT_MAX_BACKOFF_MS;
    this.maxInboundBodyBytes = options.maxInboundBodyBytes ?? DEFAULT_MAX_INBOUND_BODY_BYTES;
    this.maxOutboundResponseBytes =
      options.maxOutboundResponseBytes ?? DEFAULT_MAX_OUTBOUND_RESPONSE_BYTES;
    this.backoffMs = this.initialBackoffMs;
    this.callbacks = {
      onStateChange: options.onStateChange,
      onPeerOnlineChange: options.onPeerOnlineChange,
      onWsJson: options.onWsJson,
      onPcScreenControl: options.onPcScreenControl
    };
  }

  getRelayUrl(): string {
    return this.relayUrl;
  }

  getState(): RelayConnectionState {
    return this.state;
  }

  getLastError(): string | null {
    return this.lastError;
  }

  isWsOpen(): boolean {
    return this.ws !== null && this.ws.readyState === WebSocket.OPEN;
  }

  isPeerOnline(): boolean {
    return this.peerOnline;
  }

  /** WS が開いていて、相手がオンラインで、かつ E2E ハンドシェイクが完了している */
  isConnected(): boolean {
    return this.isWsOpen() && this.peerOnline && this.session?.isEstablished === true;
  }

  start(): void {
    if (!this.stopped) return;
    this.stopped = false;
    this.backoffMs = this.initialBackoffMs;
    this.openWebSocket();
  }

  stop(nextState: RelayConnectionState = 'idle'): void {
    this.stopped = true;
    this.clearTimers();
    this.clearPendingTransfers('リレートンネルを停止しました。');

    const prevPeer = this.reportedOnline;
    this.peerOnline = false;
    this.reportedOnline = false;
    this.session?.dropSession();
    this.session = null;

    const currentWs = this.ws;
    this.ws = null;
    if (currentWs) {
      currentWs.removeAllListeners();
      // ws は CONNECTING 中に terminate/close すると非同期で error イベントを emit するため受け皿を残す
      currentWs.on('error', () => {});
      try {
        if (currentWs.readyState === WebSocket.OPEN) {
          currentWs.close(1000, 'client_stop');
        } else {
          currentWs.terminate();
        }
      } catch {
        // 終了時エラーは無視
      }
    }

    if (prevPeer) {
      this.callbacks.onPeerOnlineChange?.(false);
    }
    this.setState(nextState, null);
  }

  /**
   * リレー経由で WS_JSON テキストメッセージを送信する。
   */
  sendWsJson(payload: unknown): boolean {
    if (!this.isConnected() || !this.ws || !this.session) return false;
    try {
      const jsonText = typeof payload === 'string' ? payload : JSON.stringify(payload);
      const frame = packRelayFrame(RELAY_FRAME_TYPES.WS_JSON, Buffer.from(jsonText, 'utf8'));
      const encrypted = this.session.encrypt(frame);
      this.ws.send(encrypted, { binary: true });
      return true;
    } catch {
      return false;
    }
  }

  /**
   * リレー経由で PC 画面フレーム (`[u32be w][u32be h][JPEG]`) を送信する。
   */
  sendPcScreenFrame(packedScreenFrame: Buffer): boolean {
    if (!this.isConnected() || !this.ws || !this.session) return false;
    if (this.ws.bufferedAmount > MAX_WS_BUFFERED_BYTES) return false;
    try {
      const frame = packRelayFrame(RELAY_FRAME_TYPES.PC_SCREEN_FRAME, packedScreenFrame);
      const encrypted = this.session.encrypt(frame);
      this.ws.send(encrypted, { binary: true });
      return true;
    } catch {
      return false;
    }
  }

  /**
   * リレー経由で Android 側 LocalHttpServer へ HTTP リクエストを送信し応答を待つ。
   */
  sendHttpRequest(params: RelayHttpRequestParams): Promise<RelayHttpResponseResult> {
    if (!this.isConnected() || !this.ws || !this.session) {
      return Promise.reject(new Error('クラウド中継経由でスマートフォンに接続されていません。'));
    }

    const id = crypto.randomUUID();
    const timeoutMs = params.timeoutMs ?? this.requestTimeoutMs;
    const body = params.body;
    const contentLength = body ? body.length : 0;
    const headers: Record<string, string> = { ...(params.headers ?? {}) };

    return new Promise<RelayHttpResponseResult>((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pendingOutboundHttp.delete(id);
        reject(new Error(`リレー HTTP リクエストがタイムアウトしました (${params.method} ${params.path})`));
      }, timeoutMs);

      this.pendingOutboundHttp.set(id, {
        resolve,
        reject,
        timer,
        started: false,
        statusCode: 0,
        headers: {},
        chunks: [],
        totalBytes: 0
      });

      try {
        this.sendEncryptedFrame(
          packRelayJsonFrame(RELAY_FRAME_TYPES.HTTP_REQ_START, {
            id,
            method: params.method,
            path: params.path,
            headers,
            contentLength
          })
        );

        if (body && body.length > 0) {
          for (let offset = 0; offset < body.length; offset += RELAY_HTTP_CHUNK_MAX_BYTES) {
            const slice = body.subarray(offset, offset + RELAY_HTTP_CHUNK_MAX_BYTES);
            this.sendEncryptedFrame(
              packRelayChunkFrame(RELAY_FRAME_TYPES.HTTP_REQ_CHUNK, id, slice)
            );
          }
        }

        this.sendEncryptedFrame(packRelayJsonFrame(RELAY_FRAME_TYPES.HTTP_REQ_END, { id }));
      } catch (err) {
        clearTimeout(timer);
        this.pendingOutboundHttp.delete(id);
        reject(err instanceof Error ? err : new Error(String(err)));
      }
    });
  }

  private setState(next: RelayConnectionState, error: string | null): void {
    if (this.state === next && this.lastError === error) return;
    this.state = next;
    this.lastError = error;
    this.callbacks.onStateChange?.(next, error);
  }

  private clearTimers(): void {
    if (this.pingTimer) {
      clearInterval(this.pingTimer);
      this.pingTimer = null;
    }
    if (this.reconnectTimer) {
      clearTimeout(this.reconnectTimer);
      this.reconnectTimer = null;
    }
  }

  private clearPendingTransfers(reason: string): void {
    for (const [id, pending] of this.pendingOutboundHttp.entries()) {
      clearTimeout(pending.timer);
      pending.reject(new Error(reason));
      this.pendingOutboundHttp.delete(id);
    }
    for (const [id, inbound] of this.pendingInboundHttp.entries()) {
      clearTimeout(inbound.timer);
      this.pendingInboundHttp.delete(id);
    }
  }

  private sendEncryptedFrame(frame: Buffer): void {
    if (!this.ws || this.ws.readyState !== WebSocket.OPEN || !this.session) {
      throw new Error('リレー WebSocket が開いていません。');
    }
    // セッション未確立の場合は encrypt が例外を投げる（静的鍵では暗号化しない）
    const packet = this.session.encrypt(frame);
    this.ws.send(packet, { binary: true });
  }

  private openWebSocket(): void {
    if (this.stopped) return;
    this.clearTimers();

    let wsUrl: string;
    try {
      wsUrl = buildRelayWsUrl(this.relayUrl, this.roomId);
    } catch (err) {
      this.setState('error', err instanceof Error ? err.message : String(err));
      return;
    }

    this.setState('connecting', null);
    // 接続ごとに新しい 32 バイト nonce でセッションを作る（再接続で必ず変わる）
    this.session = new RelaySession({
      helloMacKey: this.helloMacKey,
      baseKey: this.baseKey,
      localRole: RELAY_ROLE_PC
    });
    this.reportedOnline = false;

    const ws = new WebSocket(wsUrl, {
      headers: {
        Authorization: `Bearer ${this.authProof}`
      }
    });
    this.ws = ws;

    let unexpectedErrorMsg: string | null = null;

    ws.on('open', () => {
      if (this.stopped || this.ws !== ws) return;
      this.backoffMs = this.initialBackoffMs;
      this.peerOnline = false;
      this.setState('waiting_peer', null);

      this.pingTimer = setInterval(() => {
        if (this.ws === ws && ws.readyState === WebSocket.OPEN) {
          ws.send('ping');
        }
      }, this.pingIntervalMs);
    });

    ws.on('unexpected-response', (_req, res) => {
      unexpectedErrorMsg = `リレー接続拒否 (HTTP ${res.statusCode ?? 0})`;
    });

    ws.on('message', (rawData, isBinary) => {
      if (this.stopped || this.ws !== ws) return;
      if (!isBinary) {
        this.handleControlTextMessage(rawDataToBuffer(rawData).toString('utf8'));
        return;
      }
      this.handleEncryptedBinaryMessage(rawDataToBuffer(rawData));
    });

    ws.on('error', (err) => {
      if (this.stopped || this.ws !== ws) return;
      if (!unexpectedErrorMsg) {
        unexpectedErrorMsg = err instanceof Error ? err.message : String(err);
      }
    });

    ws.on('close', (code) => {
      if (this.ws !== ws) return;
      this.ws = null;
      this.clearTimers();
      this.clearPendingTransfers('リレー接続が切断されました。');

      const wasReportedOnline = this.reportedOnline;
      this.peerOnline = false;
      this.reportedOnline = false;
      this.session?.dropSession();
      if (wasReportedOnline) {
        this.callbacks.onPeerOnlineChange?.(false);
      }

      if (this.stopped) return;

      const errorDetail = unexpectedErrorMsg ?? (code !== 1000 ? `リレー切断 (code=${code})` : null);
      if (errorDetail) {
        this.setState('error', errorDetail);
      } else {
        this.setState('connecting', null);
      }
      this.scheduleReconnect();
    });
  }

  private scheduleReconnect(): void {
    if (this.stopped) return;
    const delay = this.backoffMs;
    this.backoffMs = Math.min(this.maxBackoffMs, this.backoffMs * 2);
    this.reconnectTimer = setTimeout(() => {
      this.reconnectTimer = null;
      this.openWebSocket();
    }, delay);
  }

  private handleControlTextMessage(text: string): void {
    if (text === 'pong') return;
    let parsed: unknown;
    try {
      parsed = JSON.parse(text);
    } catch {
      return;
    }
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return;
    const obj = parsed as Record<string, unknown>;
    if (obj.relay === 'status' && typeof obj.peerOnline === 'boolean') {
      this.peerOnline = obj.peerOnline;
      if (obj.peerOnline) {
        // 相手がオンラインになったら HELLO を送ってハンドシェイクを始める
        this.sendHello();
      } else {
        // 相手が落ちたらセッションを破棄（古い鍵・相手 nonce は使い回さない）
        this.session?.dropSession();
      }
      this.refreshConnectivity();
    }
  }

  /** 現在の相手 nonce（未知なら 0 埋め）を添えて HELLO を送る。 */
  private sendHello(): void {
    if (!this.ws || this.ws.readyState !== WebSocket.OPEN || !this.session) return;
    try {
      this.ws.send(this.session.createHello(), { binary: true });
    } catch {
      // 送信失敗は無視（切断時に再接続される）
    }
  }

  /**
   * 「相手オンライン」かつ「ハンドシェイク完了」のときだけ通信可能（connected）とみなし、状態と通知を更新する。
   */
  private refreshConnectivity(): void {
    const usable = this.peerOnline && this.session?.isEstablished === true;
    if (this.isWsOpen()) {
      this.setState(usable ? 'connected' : 'waiting_peer', null);
    }
    if (usable !== this.reportedOnline) {
      this.reportedOnline = usable;
      if (!usable) {
        this.clearPendingTransfers('相手端末がリレーから切断されました。');
      }
      this.callbacks.onPeerOnlineChange?.(usable);
    }
  }

  private handleEncryptedBinaryMessage(packet: Buffer): void {
    if (!this.session) return;

    // HELLO パケット（ハンドシェイク）
    if (packet.length === RELAY_HELLO_PACKET_BYTES && packet[1] === RELAY_HELLO_TYPE) {
      const result = this.session.handleHello(packet);
      if (!result.valid) return;
      if (result.reply && this.ws && this.ws.readyState === WebSocket.OPEN) {
        try {
          this.ws.send(result.reply, { binary: true });
        } catch {
          // 送信失敗は無視
        }
      }
      if (result.newSession) {
        // 新セッションに切り替わったので、旧セッションの途中経過は破棄する
        this.clearPendingTransfers('E2E セッションが切り替わりました。');
      }
      this.refreshConnectivity();
      return;
    }

    let plaintext: Buffer;
    try {
      plaintext = this.session.decrypt(packet);
    } catch {
      // 復号・リプレイ・方向検証失敗パケットは破棄
      return;
    }

    let frame: { frameType: number; payload: Buffer };
    try {
      frame = unpackRelayFrame(plaintext);
    } catch {
      return;
    }

    switch (frame.frameType) {
      case RELAY_FRAME_TYPES.WS_JSON: {
        this.callbacks.onWsJson?.(frame.payload.toString('utf8'));
        break;
      }
      case RELAY_FRAME_TYPES.PC_SCREEN_CTRL: {
        try {
          const parsed = JSON.parse(frame.payload.toString('utf8')) as {
            action?: unknown;
            quality?: unknown;
          };
          if (
            parsed &&
            (parsed.action === 'start' || parsed.action === 'stop' || parsed.action === 'quality')
          ) {
            const quality =
              parsed.quality === 'low' || parsed.quality === 'normal' ? parsed.quality : undefined;
            this.callbacks.onPcScreenControl?.({ action: parsed.action, quality });
          }
        } catch {
          // 不正 JSON は無視
        }
        break;
      }
      case RELAY_FRAME_TYPES.HTTP_REQ_START: {
        this.handleInboundHttpStart(frame.payload);
        break;
      }
      case RELAY_FRAME_TYPES.HTTP_REQ_CHUNK: {
        this.handleInboundHttpChunk(frame.payload);
        break;
      }
      case RELAY_FRAME_TYPES.HTTP_REQ_END: {
        this.handleInboundHttpEnd(frame.payload);
        break;
      }
      case RELAY_FRAME_TYPES.HTTP_RES_START: {
        this.handleOutboundHttpResStart(frame.payload);
        break;
      }
      case RELAY_FRAME_TYPES.HTTP_RES_CHUNK: {
        this.handleOutboundHttpResChunk(frame.payload);
        break;
      }
      case RELAY_FRAME_TYPES.HTTP_RES_END: {
        this.handleOutboundHttpResEnd(frame.payload);
        break;
      }
      case RELAY_FRAME_TYPES.HTTP_ERR: {
        this.handleOutboundHttpErr(frame.payload);
        break;
      }
    }
  }

  private handleOutboundHttpResStart(payload: Buffer): void {
    let parsed: { id?: unknown; status?: unknown; headers?: unknown };
    try {
      parsed = JSON.parse(payload.toString('utf8')) as {
        id?: unknown;
        status?: unknown;
        headers?: unknown;
      };
    } catch {
      return;
    }
    if (typeof parsed.id !== 'string') return;
    const pending = this.pendingOutboundHttp.get(parsed.id);
    if (!pending) return;
    pending.started = true;
    pending.statusCode = typeof parsed.status === 'number' ? parsed.status : 500;
    const normalizedHeaders: Record<string, string> = {};
    if (parsed.headers && typeof parsed.headers === 'object' && !Array.isArray(parsed.headers)) {
      for (const [k, v] of Object.entries(parsed.headers as Record<string, unknown>)) {
        if (typeof v === 'string') {
          normalizedHeaders[k.toLowerCase()] = v;
        }
      }
    }
    pending.headers = normalizedHeaders;
  }

  private handleOutboundHttpResChunk(payload: Buffer): void {
    let unpacked: { id: string; chunk: Buffer };
    try {
      unpacked = unpackRelayChunkPayload(payload);
    } catch {
      return;
    }
    const pending = this.pendingOutboundHttp.get(unpacked.id);
    if (!pending || !pending.started) return;

    pending.totalBytes += unpacked.chunk.length;
    if (pending.totalBytes > this.maxOutboundResponseBytes) {
      clearTimeout(pending.timer);
      this.pendingOutboundHttp.delete(unpacked.id);
      pending.reject(new Error('リレー HTTP レスポンスサイズが上限を超えました。'));
      return;
    }
    pending.chunks.push(unpacked.chunk);
  }

  private handleOutboundHttpResEnd(payload: Buffer): void {
    let parsed: { id?: unknown };
    try {
      parsed = JSON.parse(payload.toString('utf8')) as { id?: unknown };
    } catch {
      return;
    }
    if (typeof parsed.id !== 'string') return;
    const pending = this.pendingOutboundHttp.get(parsed.id);
    if (!pending) return;

    clearTimeout(pending.timer);
    this.pendingOutboundHttp.delete(parsed.id);
    if (!pending.started) {
      pending.reject(new Error('HTTP_RES_START を受信する前に HTTP_RES_END が届きました。'));
      return;
    }
    pending.resolve({
      statusCode: pending.statusCode,
      headers: pending.headers,
      body: Buffer.concat(pending.chunks)
    });
  }

  private handleOutboundHttpErr(payload: Buffer): void {
    let parsed: { id?: unknown; message?: unknown };
    try {
      parsed = JSON.parse(payload.toString('utf8')) as { id?: unknown; message?: unknown };
    } catch {
      return;
    }
    if (typeof parsed.id !== 'string') return;
    const pending = this.pendingOutboundHttp.get(parsed.id);
    if (!pending) return;
    clearTimeout(pending.timer);
    this.pendingOutboundHttp.delete(parsed.id);
    const msg = typeof parsed.message === 'string' && parsed.message ? parsed.message : 'リレー HTTP エラー';
    pending.reject(new Error(msg));
  }

  private handleInboundHttpStart(payload: Buffer): void {
    let parsed: { id?: unknown; method?: unknown; path?: unknown; headers?: unknown };
    try {
      parsed = JSON.parse(payload.toString('utf8')) as {
        id?: unknown;
        method?: unknown;
        path?: unknown;
        headers?: unknown;
      };
    } catch {
      return;
    }
    if (typeof parsed.id !== 'string' || !parsed.id) return;
    const id = parsed.id;

    if (
      (parsed.method !== 'GET' && parsed.method !== 'POST') ||
      typeof parsed.path !== 'string' ||
      !parsed.path.startsWith('/')
    ) {
      this.sendInboundHttpError(id, '不正な HTTP リクエストヘッダです。');
      return;
    }

    const existing = this.pendingInboundHttp.get(id);
    if (existing) {
      clearTimeout(existing.timer);
      this.pendingInboundHttp.delete(id);
    }

    const timer = setTimeout(() => {
      this.pendingInboundHttp.delete(id);
      this.sendInboundHttpError(id, 'リレー HTTP リクエスト受信がタイムアウトしました。');
    }, this.requestTimeoutMs);

    const headers: Record<string, string> = {};
    if (parsed.headers && typeof parsed.headers === 'object' && !Array.isArray(parsed.headers)) {
      for (const [k, v] of Object.entries(parsed.headers as Record<string, unknown>)) {
        if (typeof v === 'string') headers[k] = v;
      }
    }

    this.pendingInboundHttp.set(id, {
      id,
      method: parsed.method,
      path: parsed.path,
      headers,
      chunks: [],
      totalBytes: 0,
      timer
    });
  }

  private handleInboundHttpChunk(payload: Buffer): void {
    let unpacked: { id: string; chunk: Buffer };
    try {
      unpacked = unpackRelayChunkPayload(payload);
    } catch {
      return;
    }
    const inbound = this.pendingInboundHttp.get(unpacked.id);
    if (!inbound) return;

    inbound.totalBytes += unpacked.chunk.length;
    if (inbound.totalBytes > this.maxInboundBodyBytes) {
      clearTimeout(inbound.timer);
      this.pendingInboundHttp.delete(unpacked.id);
      this.sendInboundHttpError(unpacked.id, 'リクエストボディサイズが上限を超えています。');
      return;
    }
    inbound.chunks.push(unpacked.chunk);
  }

  private handleInboundHttpEnd(payload: Buffer): void {
    let parsed: { id?: unknown };
    try {
      parsed = JSON.parse(payload.toString('utf8')) as { id?: unknown };
    } catch {
      return;
    }
    if (typeof parsed.id !== 'string') return;
    const inbound = this.pendingInboundHttp.get(parsed.id);
    if (!inbound) return;

    clearTimeout(inbound.timer);
    this.pendingInboundHttp.delete(inbound.id);

    const body = Buffer.concat(inbound.chunks);
    void this.forwardInboundToLocalPcServer(inbound.id, inbound.method, inbound.path, inbound.headers, body);
  }

  private sendInboundHttpError(id: string, message: string): void {
    if (!this.isWsOpen() || !this.session) return;
    try {
      this.sendEncryptedFrame(
        packRelayJsonFrame(RELAY_FRAME_TYPES.HTTP_ERR, { id, message })
      );
    } catch {
      // 送信時エラーは無視
    }
  }

  /**
   * 受信したリレー HTTP リクエストを PC 自身の https://127.0.0.1:<localPort> へ
   * 自己署名 certFingerprint ピンニング付き TLS 接続で安全に転送する。
   */
  private async forwardInboundToLocalPcServer(
    id: string,
    method: 'GET' | 'POST',
    reqPath: string,
    rawHeaders: Record<string, string>,
    body: Buffer
  ): Promise<void> {
    const localPort = this.getLocalPcPort();
    const expectedFp = this.getPcCertFingerprint();
    if (!isValidCertFingerprint(expectedFp)) {
      this.sendInboundHttpError(id, 'PC 証明書フィンガープリントが未初期化です。');
      return;
    }

    try {
      const response = await this.pinnedLocalLoopbackRequest(
        localPort,
        expectedFp,
        method,
        reqPath,
        sanitizeInboundHeaders(rawHeaders, body.length),
        body
      );

      if (!this.isWsOpen() || !this.session) return;

      this.sendEncryptedFrame(
        packRelayJsonFrame(RELAY_FRAME_TYPES.HTTP_RES_START, {
          id,
          status: response.statusCode,
          headers: response.headers,
          contentLength: response.body.length
        })
      );

      for (let offset = 0; offset < response.body.length; offset += RELAY_HTTP_CHUNK_MAX_BYTES) {
        const slice = response.body.subarray(offset, offset + RELAY_HTTP_CHUNK_MAX_BYTES);
        this.sendEncryptedFrame(
          packRelayChunkFrame(RELAY_FRAME_TYPES.HTTP_RES_CHUNK, id, slice)
        );
      }

      this.sendEncryptedFrame(packRelayJsonFrame(RELAY_FRAME_TYPES.HTTP_RES_END, { id }));
    } catch (err) {
      this.sendInboundHttpError(id, err instanceof Error ? err.message : String(err));
    }
  }

  private pinnedLocalLoopbackRequest(
    port: number,
    expectedCertFingerprint: string,
    method: 'GET' | 'POST',
    reqPath: string,
    headers: Record<string, string>,
    body: Buffer
  ): Promise<RelayHttpResponseResult> {
    return new Promise((resolve, reject) => {
      const timeoutMs = this.requestTimeoutMs;

      class PinnedLoopbackAgent extends https.Agent {
        override createConnection(
          opts: https.RequestOptions,
          oncreate?: (err: Error | null, stream: Duplex) => void
        ): Duplex | null | undefined {
          const sock = tls.connect({
            host: '127.0.0.1',
            port: typeof opts.port === 'number' ? opts.port : port,
            rejectUnauthorized: false,
            servername: undefined
          });
          let settled = false;
          const finish = (err: Error | null, s?: tls.TLSSocket) => {
            if (settled) return;
            settled = true;
            oncreate?.(err, (s ?? sock) as unknown as Duplex);
          };
          sock.setTimeout(timeoutMs, () => {
            const err = new Error('ローカルループバック TLS 接続がタイムアウトしました。');
            sock.destroy(err);
            finish(err);
          });
          sock.once('error', (err) => finish(err));
          sock.once('secureConnect', () => {
            try {
              const peerCert = sock.getPeerCertificate(true);
              if (!peerCert || !peerCert.raw || peerCert.raw.length === 0) {
                const err = new Error('ローカルサーバー証明書の DER を取得できません。');
                sock.destroy(err);
                finish(err);
                return;
              }
              const actualFp = computeCertFingerprintFromDer(Buffer.from(peerCert.raw));
              if (!constantTimeEqual(actualFp, expectedCertFingerprint)) {
                const err = new Error('ローカルサーバー証明書のフィンガープリントが一致しません。');
                sock.destroy(err);
                finish(err);
                return;
              }
              sock.setTimeout(0);
              finish(null, sock);
            } catch (e) {
              const err = e instanceof Error ? e : new Error(String(e));
              sock.destroy(err);
              finish(err);
            }
          });
          return undefined;
        }
      }

      const agent = new PinnedLoopbackAgent({ keepAlive: false });
      const req = https.request(
        {
          host: '127.0.0.1',
          port,
          method,
          path: reqPath,
          headers,
          agent,
          timeout: timeoutMs
        },
        (res) => {
          const chunks: Buffer[] = [];
          res.on('data', (chunk: Buffer | string) => {
            chunks.push(typeof chunk === 'string' ? Buffer.from(chunk) : chunk);
          });
          res.on('end', () => {
            agent.destroy();
            resolve({
              statusCode: res.statusCode ?? 500,
              headers: flattenResponseHeaders(res.headers),
              body: Buffer.concat(chunks)
            });
          });
        }
      );

      req.on('timeout', () => {
        req.destroy(new Error(`ローカルループバック HTTP がタイムアウトしました (${method} ${reqPath})`));
      });
      req.on('error', (err) => {
        agent.destroy();
        reject(err);
      });

      if (body.length > 0) {
        req.write(body);
      }
      req.end();
    });
  }
}
