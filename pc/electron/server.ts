import crypto from 'node:crypto';
import type { IncomingMessage, ServerResponse } from 'node:http';
import https from 'node:https';
import type { Duplex } from 'node:stream';
import { WebSocket, WebSocketServer, type RawData } from 'ws';
import { RELAY_VIRTUAL_HOST } from './client';
import { buildPairProof, parsePairKey } from './pairProof';
import {
  CLIPBOARD_IMAGE_MAX_BYTES,
  CLIPBOARD_TEXT_MAX_BYTES,
  hashClipboardBuffer,
  hashClipboardText,
  isValidCameraScanMode,
  isValidCertFingerprint,
  isValidHttpUrl,
  isValidPhoneControl,
  isValidRemoteInput,
  isValidSeamlessCursorEvent,
  PC_SERVER_PORT,
  PROTOCOL_VERSION,
  unpackScreenFrame,
  WS_KEEPALIVE_INTERVAL_MS,
  type CameraScanMode,
  type ClipboardOrigin,
  type ClipboardResponse,
  type DeviceStatusMessage,
  type FindPhoneAction,
  type HealthResponse,
  type NotificationPostedMessage,
  type NotificationRemovedMessage,
  type OpenUrlResponse,
  type PairRequest,
  type PairResponse,
  type PcScreenQualityMessage,
  type PhoneControlCommand,
  type PhoneControlWsMessage,
  type PhoneScreenControlAction,
  type PhoneScreenStateMessage,
  type PhotoItem,
  type RemoteInputCommand,
  type ScreenQuality,
  type SeamlessCursorEventCommand,
  type SeamlessCursorEventMessage,
  type SeamlessCursorSide,
  type TransferKind,
  type UploadResponse,
  type WsHelloMessage,
  type WsMessage,
  type WsNetworkStatusMessage
} from './protocol';
import type { PcScreenStreamer } from './pcScreenStreamer';
import { RemotePowerControlDisabledError } from './remoteControl';
import { extractBearerToken, PairedDeviceLimitError, type SecurityManager } from './security';
import type { ReceiveFileResult, TransferManager } from './transfer';
import type { PairedDeviceInfo } from './types';
import { decideKeepalive } from './wsKeepalive';
import { transferActivity } from './transferActivity';

/** 中継など、直結 WebSocket 以外の経路へ文字列を送る関数（送れたら true） */
export type RelayWsSender = (rawText: string) => boolean;

export interface LinkFlowServerCallbacks {
  onPaired?: (device: PairedDeviceInfo, remoteIp: string | null) => void;
  onFileReceived?: (info: {
    transferId: string;
    fileName: string;
    kind: TransferKind;
    size: number;
    scanRequestId?: string | null;
    result: ReceiveFileResult;
    /** 送ってきた端末（複数端末の区別用） */
    deviceId?: string;
  }) => void;
  // 以下のコールバックの最後の引数 deviceId は、メッセージを送ってきた端末（複数端末の区別用）
  onOpenUrl?: (url: string, deviceId?: string) => void | Promise<void>;
  onWsConnected?: (remoteIp: string | null, deviceId?: string) => void;
  /** その端末の直結 WebSocket が（最後の 1 本まで）切れたとき */
  onWsDisconnected?: (deviceId?: string) => void;
  onWsHello?: (msg: WsHelloMessage, remoteIp: string | null, deviceId?: string) => void;
  onWsNetworkStatus?: (msg: WsNetworkStatusMessage, remoteIp: string | null, deviceId?: string) => void;
  onWsPhotoAdded?: (item: PhotoItem, deviceId?: string) => void;
  // Phase 2 コールバック
  onClipboardText?: (msg: {
    text: string;
    hash: string;
    origin: ClipboardOrigin;
    ts: number;
    deviceId?: string;
  }) => void | Promise<void>;
  onClipboardImage?: (msg: {
    pngBuffer: Buffer;
    hash: string;
    origin: ClipboardOrigin;
    ts: number;
    deviceId?: string;
  }) => void | Promise<void>;
  onNotificationPosted?: (msg: NotificationPostedMessage, deviceId?: string) => void;
  onNotificationRemoved?: (msg: NotificationRemovedMessage, deviceId?: string) => void;
  onDeviceStatus?: (msg: DeviceStatusMessage, deviceId?: string) => void;
  onPresentationState?: (active: boolean, deviceId: string) => void;
  onRemoteInput?: (cmd: RemoteInputCommand, deviceId?: string) => void | Promise<void>;
  // Phase 3 コールバック
  onPhoneScreenState?: (msg: PhoneScreenStateMessage, deviceId?: string) => void;
  onPhoneScreenFrame?: (frame: { width: number; height: number; jpegBuffer: Buffer }) => void;
  onPcScreenFrame?: (packedFrame: Buffer) => void;
}

export interface LinkFlowServerOptions {
  port?: number;
  host?: string;
  maxUploadBytes?: number;
  keepaliveIntervalMs?: number;
  security: SecurityManager;
  transfer: TransferManager;
  pcScreenStreamer?: PcScreenStreamer;
  callbacks?: LinkFlowServerCallbacks;
}

function sendJson(res: ServerResponse, statusCode: number, data: unknown): void {
  const body = JSON.stringify(data);
  res.writeHead(statusCode, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': Buffer.byteLength(body)
  });
  res.end(body);
}

function sendUnauthorized(res: ServerResponse): void {
  sendJson(res, 401, { error: 'unauthorized' });
}

function extractRemoteIp(rawAddress: string | undefined): string | null {
  if (!rawAddress) return null;
  if (rawAddress.startsWith('::ffff:')) {
    return rawAddress.slice(7);
  }
  if (rawAddress === '::1') return '127.0.0.1';
  return rawAddress;
}

/** 中継トンネル経由だと相手 IP が自分自身（ループバック）になる。LAN の IP として保存しないための判定 */
export function isLoopbackAddress(rawAddress: string | null | undefined): boolean {
  if (!rawAddress) return false;
  return (
    rawAddress === '127.0.0.1' ||
    rawAddress === '::1' ||
    rawAddress.toLowerCase() === '::ffff:127.0.0.1'
  );
}

function readBodyBuffer(req: IncomingMessage, maxBytes: number): Promise<Buffer> {
  return new Promise((resolve, reject) => {
    const chunks: Buffer[] = [];
    let total = 0;
    let settled = false;

    req.on('data', (chunk: Buffer | string) => {
      if (settled) return;
      const buf = typeof chunk === 'string' ? Buffer.from(chunk) : chunk;
      total += buf.length;
      if (total > maxBytes) {
        settled = true;
        reject(new Error('PAYLOAD_TOO_LARGE'));
        req.destroy();
        return;
      }
      chunks.push(buf);
    });

    req.on('end', () => {
      if (settled) return;
      settled = true;
      resolve(Buffer.concat(chunks));
    });

    req.on('error', (err) => {
      if (settled) return;
      settled = true;
      reject(err);
    });
  });
}

function safeDecodeURIComponent(value: string): string {
  try {
    return decodeURIComponent(value);
  } catch {
    return value;
  }
}

function normalizeTransferKind(raw: string | string[] | undefined): TransferKind {
  const val = Array.isArray(raw) ? raw[0] : raw;
  if (val === 'photo' || val === 'file' || val === 'apk') {
    return val;
  }
  return 'file';
}

function rawDataToBuffer(rawData: RawData): Buffer {
  if (Buffer.isBuffer(rawData)) {
    return rawData;
  }
  if (Array.isArray(rawData)) {
    return Buffer.concat(rawData);
  }
  return Buffer.from(rawData);
}

/**
 * PC 側 HTTPS + WSS サーバー（ポート 51820, 0.0.0.0 バインド）。
 */
export class LinkFlowServer {
  private readonly port: number;
  private readonly host: string;
  private readonly maxUploadBytes: number;
  private readonly keepaliveIntervalMs: number;
  private readonly security: SecurityManager;
  private readonly transfer: TransferManager;
  private readonly pcScreenStreamer?: PcScreenStreamer;
  private readonly callbacks: LinkFlowServerCallbacks;

  private httpsServer: https.Server | null = null;
  private wss: WebSocketServer | null = null;
  private phoneScreenWss: WebSocketServer | null = null;
  private pcScreenWss: WebSocketServer | null = null;
  private activeSockets = new Set<WebSocket>();
  /** 端末ごとの直結 WebSocket（1 端末が複数本つなぐことも許す） */
  private deviceSockets = new Map<string, Set<WebSocket>>();
  private socketDevice = new WeakMap<WebSocket, string>();
  /** 認証済みのアップグレード要求 → 端末 ID */
  private requestDevice = new WeakMap<IncomingMessage, string>();
  /** 直結 WebSocket の生存確認の状態（wsKeepalive.ts の decideKeepalive に渡す） */
  private socketKeepalive = new WeakMap<
    WebSocket,
    { lastInboundAt: number; pingSentAt: number | null; nextPingInMs: number | null }
  >();
  private phoneScreenSockets = new Set<WebSocket>();
  private pcScreenSockets = new Set<WebSocket>();
  private keepaliveTimer: NodeJS.Timeout | null = null;
  private boundPort: number | null = null;
  /** 端末ごとの中継経路 */
  private relaySenders = new Map<string, RelayWsSender>();
  /** 端末を指定せずに登録された中継経路（アクティブ端末の分として扱う。後方互換） */
  private legacyRelaySender: RelayWsSender | null = null;
  private externalPcScreenSubscriber = false;

  constructor(options: LinkFlowServerOptions) {
    this.port = options.port ?? PC_SERVER_PORT;
    this.host = options.host ?? '0.0.0.0';
    this.maxUploadBytes = options.maxUploadBytes ?? 1024 * 1024 * 1024; // 1 GiB
    this.keepaliveIntervalMs = Math.max(10, options.keepaliveIntervalMs ?? WS_KEEPALIVE_INTERVAL_MS);
    this.security = options.security;
    this.transfer = options.transfer;
    this.pcScreenStreamer = options.pcScreenStreamer;
    this.callbacks = options.callbacks ?? {};

    if (this.pcScreenStreamer) {
      this.pcScreenStreamer.setFrameListener((packedFrame) => {
        this.broadcastPcScreenFrame(packedFrame);
        this.callbacks.onPcScreenFrame?.(packedFrame);
      });
    }
  }

  /**
   * 中継経路を登録する。
   * - setRelaySender(sender): 端末を指定しない従来の形（アクティブ端末の分として扱う）
   * - setRelaySender(deviceId, sender): 端末ごとの中継経路。null で解除
   */
  setRelaySender(sender: RelayWsSender | null): void;
  setRelaySender(deviceId: string, sender: RelayWsSender | null): void;
  setRelaySender(first: string | RelayWsSender | null, second?: RelayWsSender | null): void {
    if (typeof first === 'string') {
      if (second) {
        this.relaySenders.set(first, second);
      } else {
        this.relaySenders.delete(first);
      }
      return;
    }
    this.legacyRelaySender = first;
  }

  private getRelaySender(deviceId: string): RelayWsSender | null {
    const own = this.relaySenders.get(deviceId);
    if (own) return own;
    if (this.legacyRelaySender && deviceId === this.security.getActiveDeviceId()) {
      return this.legacyRelaySender;
    }
    return null;
  }

  /** 送信先になりうる端末 ID（直結で接続中・中継経路あり） */
  private knownDeviceIds(): string[] {
    const ids = new Set<string>();
    for (const id of this.deviceSockets.keys()) ids.add(id);
    for (const id of this.relaySenders.keys()) ids.add(id);
    if (this.legacyRelaySender) {
      const active = this.security.getActiveDeviceId();
      if (active) ids.add(active);
    }
    return [...ids];
  }

  setExternalPcScreenSubscriber(active: boolean): void {
    this.externalPcScreenSubscriber = active;
    this.updatePcScreenSubscribers();
  }

  /**
   * クラウド中継など外部経路から受信した WS JSON テキストメッセージを処理する。
   */
  dispatchExternalWsMessage(rawText: string, deviceId?: string): void {
    const sourceId = deviceId ?? this.security.getActiveDeviceId() ?? undefined;
    try {
      const msg = JSON.parse(rawText) as WsMessage;
      this.handleWsMessage(
        msg,
        RELAY_VIRTUAL_HOST,
        (replyText) => {
          if (sourceId) this.getRelaySender(sourceId)?.(replyText);
        },
        sourceId
      );
    } catch {
      // 不正 JSON メッセージは無視
    }
  }

  get listeningPort(): number {
    return this.boundPort ?? this.port;
  }

  /** いずれかの端末が直結 WebSocket でつながっているか */
  get hasActiveWsClient(): boolean {
    for (const ws of this.activeSockets) {
      if (ws.readyState === WebSocket.OPEN) return true;
    }
    return false;
  }

  /** 指定した端末が直結 WebSocket でつながっているか */
  hasActiveWsClientFor(deviceId: string): boolean {
    const set = this.deviceSockets.get(deviceId);
    if (!set) return false;
    for (const ws of set) {
      if (ws.readyState === WebSocket.OPEN) return true;
    }
    return false;
  }

  /** 直結 WebSocket でつながっている端末の ID 一覧 */
  getConnectedDeviceIds(): string[] {
    return [...this.deviceSockets.keys()].filter((id) => this.hasActiveWsClientFor(id));
  }

  async start(): Promise<number> {
    if (this.httpsServer) {
      return this.listeningPort;
    }

    const identity = this.security.getOrCreateIdentity();
    const httpsServer = https.createServer(
      {
        cert: identity.certPem,
        key: identity.keyPem
      },
      (req, res) => {
        void this.handleHttpRequest(req, res);
      }
    );

    const wss = new WebSocketServer({ noServer: true });
    wss.on('connection', (ws, req) => {
      this.handleWsConnection(ws, req);
    });

    const phoneScreenWss = new WebSocketServer({ noServer: true });
    phoneScreenWss.on('connection', (ws, req) => {
      this.handlePhoneScreenWsConnection(ws, req);
    });

    const pcScreenWss = new WebSocketServer({ noServer: true });
    pcScreenWss.on('connection', (ws, req) => {
      this.handlePcScreenWsConnection(ws, req);
    });

    httpsServer.on('upgrade', (req, socket, head) => {
      this.handleUpgrade(req, socket, head);
    });

    await new Promise<void>((resolve, reject) => {
      httpsServer.once('error', reject);
      httpsServer.listen(this.port, this.host, () => {
        httpsServer.removeListener('error', reject);
        resolve();
      });
    });

    const address = httpsServer.address();
    this.boundPort = typeof address === 'object' && address ? address.port : this.port;
    this.httpsServer = httpsServer;
    this.wss = wss;
    this.phoneScreenWss = phoneScreenWss;
    this.pcScreenWss = pcScreenWss;

    return this.boundPort;
  }

  private ensureKeepaliveTimer(): void {
    if (this.keepaliveTimer) return;
    const tickMs = Math.max(10, Math.round(this.keepaliveIntervalMs / 15));
    let lastTickAt = Date.now();
    this.keepaliveTimer = setInterval(() => {
      const now = Date.now();
      // PC のスリープなどでタイマーが止まっていた間は、相手の無応答に数えない
      const stalled = now - lastTickAt > tickMs * 5 + 1_000;
      lastTickAt = now;
      for (const ws of this.activeSockets) {
        const state = this.socketKeepalive.get(ws);
        if (!state || ws.readyState !== WebSocket.OPEN) continue;
        if (stalled) state.pingSentAt = null;
        const action = decideKeepalive({ now, ...state, intervalMs: this.keepaliveIntervalMs });
        if (action === 'ping') {
          state.pingSentAt = now;
          ws.send(JSON.stringify({ type: 'ping', ts: now } satisfies WsMessage));
        } else if (action === 'terminate') {
          ws.terminate();
        }
      }
    }, tickMs);
  }

  private stopKeepaliveTimerIfIdle(): void {
    if (this.activeSockets.size === 0 && this.keepaliveTimer) {
      clearInterval(this.keepaliveTimer);
      this.keepaliveTimer = null;
    }
  }

  async stop(): Promise<void> {
    if (this.keepaliveTimer) {
      clearInterval(this.keepaliveTimer);
      this.keepaliveTimer = null;
    }

    for (const ws of this.activeSockets) {
      try {
        ws.terminate();
      } catch {
        // 終了時エラーは無視
      }
    }
    this.activeSockets.clear();
    this.deviceSockets.clear();

    for (const ws of this.phoneScreenSockets) {
      try {
        ws.terminate();
      } catch {
        // 終了時エラーは無視
      }
    }
    this.phoneScreenSockets.clear();

    for (const ws of this.pcScreenSockets) {
      try {
        ws.terminate();
      } catch {
        // 終了時エラーは無視
      }
    }
    this.pcScreenSockets.clear();
    this.externalPcScreenSubscriber = false;
    this.pcScreenStreamer?.setSubscriberCount(0);

    if (this.wss) {
      await new Promise<void>((resolve) => {
        this.wss?.close(() => resolve());
      });
      this.wss = null;
    }

    if (this.phoneScreenWss) {
      await new Promise<void>((resolve) => {
        this.phoneScreenWss?.close(() => resolve());
      });
      this.phoneScreenWss = null;
    }

    if (this.pcScreenWss) {
      await new Promise<void>((resolve) => {
        this.pcScreenWss?.close(() => resolve());
      });
      this.pcScreenWss = null;
    }

    if (this.httpsServer) {
      await new Promise<void>((resolve) => {
        this.httpsServer?.close(() => resolve());
      });
      this.httpsServer = null;
    }

    this.boundPort = null;
  }

  /**
   * 1 台の端末へ送る。直結 WebSocket が開いていればそれ、無ければ中継経路で送る。
   * （端末ごとの「直結 / 中継」の切り替えはここ 1 か所に集めている）
   */
  private sendSerializedToDevice(deviceId: string, serialized: string): boolean {
    let sent = false;
    const sockets = this.deviceSockets.get(deviceId);
    if (sockets) {
      for (const ws of sockets) {
        if (ws.readyState === WebSocket.OPEN) {
          ws.send(serialized);
          sent = true;
        }
      }
    }
    if (!sent) {
      const relay = this.getRelaySender(deviceId);
      if (relay) {
        return relay(serialized);
      }
    }
    return sent;
  }

  /**
   * メッセージを送る。deviceId を指定するとその端末だけ、省略すると接続中の全端末へ送る。
   * 全端末への送信は端末ごとに独立で、1 台でも送れれば true。
   */
  private broadcastWs(payload: WsMessage, deviceId?: string): boolean {
    const serialized = JSON.stringify(payload);
    if (deviceId) {
      return this.sendSerializedToDevice(deviceId, serialized);
    }
    let sent = false;
    for (const id of this.knownDeviceIds()) {
      if (this.sendSerializedToDevice(id, serialized)) {
        sent = true;
      }
    }
    return sent;
  }

  /**
   * 指定した端末へ WebSocket メッセージを送る（直結優先・無ければ中継）。
   */
  sendWsToDevice(deviceId: string, payload: WsMessage): boolean {
    return this.broadcastWs(payload, deviceId);
  }

  /**
   * 接続中の Android WebSocket クライアントへ open_url メッセージを送信する。
   */
  sendWsOpenUrl(url: string, deviceId?: string): boolean {
    if (!isValidHttpUrl(url)) return false;
    return this.broadcastWs({ type: 'open_url', url }, deviceId);
  }

  /**
   * 接続中の Android WebSocket クライアントへ clipboard_sync（テキスト）を送信する。
   */
  sendWsClipboardText(text: string, hash = hashClipboardText(text), deviceId?: string): boolean {
    if (Buffer.byteLength(text, 'utf8') > CLIPBOARD_TEXT_MAX_BYTES) return false;
    // deviceId を省略すると接続中の全端末へ送る（PC → 全端末。端末間の再転送はしない）
    return this.broadcastWs(
      {
        type: 'clipboard_sync',
        kind: 'text',
        text,
        hash,
        origin: 'pc',
        ts: Date.now()
      },
      deviceId
    );
  }

  /**
   * 接続中の Android WebSocket クライアントへ notification_reply を送信する。
   */
  sendWsNotificationReply(key: string, text: string, deviceId?: string): boolean {
    if (!key || !text) return false;
    return this.broadcastWs(
      {
        type: 'notification_reply',
        key,
        text
      },
      deviceId
    );
  }

  /**
   * 接続中の Android WebSocket クライアントへ find_phone を送信する。
   */
  sendWsFindPhone(action: FindPhoneAction, deviceId?: string): boolean {
    return this.broadcastWs(
      {
        type: 'find_phone',
        action
      },
      deviceId
    );
  }

  /**
   * Phase 3: 接続中の Android WebSocket クライアントへ phone_screen_control を送信する。
   */
  sendWsPhoneScreenControl(
    action: PhoneScreenControlAction,
    quality: ScreenQuality = 'normal',
    deviceId?: string
  ): boolean {
    return this.broadcastWs(
      {
        type: 'phone_screen_control',
        action,
        quality
      },
      deviceId
    );
  }

  /**
   * Phase 3: 接続中の Android WebSocket クライアントへ phone_control を送信する。
   */
  sendWsPhoneControl(command: PhoneControlCommand, deviceId?: string): boolean {
    if (!isValidPhoneControl(command)) return false;
    const payload: PhoneControlWsMessage = {
      ...command,
      type: 'phone_control'
    };
    return this.broadcastWs(payload, deviceId);
  }

  /**
   * Phase 4: 接続中の Android WebSocket クライアントへ seamless_cursor_state を送信する。
   */
  sendWsSeamlessCursorState(active: boolean, side: SeamlessCursorSide, deviceId?: string): boolean {
    const normalizedSide: SeamlessCursorSide = side === 'left' ? 'left' : 'right';
    return this.broadcastWs(
      {
        type: 'seamless_cursor_state',
        active: Boolean(active),
        side: normalizedSide
      },
      deviceId
    );
  }

  /**
   * Phase 4: 接続中の Android WebSocket クライアントへ seamless_cursor_event を送信する。
   */
  sendWsSeamlessCursorEvent(command: SeamlessCursorEventCommand, deviceId?: string): boolean {
    if (!isValidSeamlessCursorEvent(command)) return false;
    const payload: SeamlessCursorEventMessage = {
      ...command,
      type: 'seamless_cursor_event'
    };
    return this.broadcastWs(payload, deviceId);
  }

  /**
   * Phase 4: 接続中の Android WebSocket クライアントへ camera_scan_request を送信する。
   */
  sendWsCameraScanRequest(requestId: string, mode: CameraScanMode, deviceId?: string): boolean {
    if (typeof requestId !== 'string' || !requestId.trim() || !isValidCameraScanMode(mode)) {
      return false;
    }
    return this.broadcastWs(
      {
        type: 'camera_scan_request',
        requestId: requestId.trim(),
        mode
      },
      deviceId
    );
  }

  private broadcastPcScreenFrame(packedFrame: Buffer): void {
    const MAX_BUFFERED_BYTES = 512 * 1024;
    for (const ws of this.pcScreenSockets) {
      if (ws.readyState === WebSocket.OPEN && ws.bufferedAmount <= MAX_BUFFERED_BYTES) {
        ws.send(packedFrame, { binary: true });
      }
    }
  }

  private updatePcScreenSubscribers(): void {
    if (!this.pcScreenStreamer) return;
    let activeCount = 0;
    for (const ws of this.pcScreenSockets) {
      if (ws.readyState === WebSocket.OPEN) {
        activeCount += 1;
      }
    }
    if (this.externalPcScreenSubscriber) {
      activeCount += 1;
    }
    this.pcScreenStreamer.setSubscriberCount(activeCount);
  }

  private getRequestPathname(req: IncomingMessage): string {
    try {
      const parsed = new URL(req.url ?? '/', 'https://localhost');
      return parsed.pathname;
    } catch {
      return '/';
    }
  }

  /**
   * Authorization: Bearer <authToken> からペアリング済み端末を特定する（全端末と定数時間で照合）。
   */
  private authenticateRequest(req: IncomingMessage): PairedDeviceInfo | null {
    const token = extractBearerToken(req.headers.authorization);
    return this.security.findPairedDeviceByToken(token);
  }

  private handleUpgrade(req: IncomingMessage, socket: Duplex, head: Buffer): void {
    const pathname = this.getRequestPathname(req);
    let targetWss: WebSocketServer | null = null;
    if (pathname === '/ws') {
      targetWss = this.wss;
    } else if (pathname === '/ws/phone-screen') {
      targetWss = this.phoneScreenWss;
    } else if (pathname === '/ws/pc-screen') {
      targetWss = this.pcScreenWss;
    }

    if (!targetWss) {
      socket.write('HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n');
      socket.destroy();
      return;
    }

    const device = this.authenticateRequest(req);
    if (!device) {
      const body = '{"error":"unauthorized"}';
      socket.write(
        `HTTP/1.1 401 Unauthorized\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${Buffer.byteLength(body)}\r\nConnection: close\r\n\r\n${body}`
      );
      socket.destroy();
      return;
    }

    this.requestDevice.set(req, device.deviceId);
    targetWss.handleUpgrade(req, socket, head, (ws) => {
      targetWss.emit('connection', ws, req);
    });
  }

  /** 画面用のソケットを端末にひも付ける（解除したときに、その端末の分だけ閉じるため） */
  private bindScreenSocket(ws: WebSocket, req: IncomingMessage): void {
    const deviceId = this.requestDevice.get(req);
    if (deviceId) this.socketDevice.set(ws, deviceId);
  }

  private isSocketDevicePaired(ws: WebSocket): boolean {
    const deviceId = this.socketDevice.get(ws);
    return deviceId !== undefined && this.security.getPairedDeviceById(deviceId) !== null;
  }

  /**
   * 端末の直結 WebSocket を、画面用も含めてすべて閉じる。
   * 認証は接続時だけなので、解除や再ペアリングで古い鍵が無効になったら、開いている接続もここで切る。
   */
  disconnectDevice(deviceId: string): void {
    for (const ws of [...this.activeSockets, ...this.phoneScreenSockets, ...this.pcScreenSockets]) {
      if (this.socketDevice.get(ws) !== deviceId) continue;
      try {
        ws.terminate();
      } catch {
        // 既に閉じている場合は無視
      }
    }
  }

  private handlePhoneScreenWsConnection(ws: WebSocket, req: IncomingMessage): void {
    this.bindScreenSocket(ws, req);
    this.phoneScreenSockets.add(ws);

    ws.on('message', (rawData) => {
      if (!this.isSocketDevicePaired(ws)) return;
      const buf = rawDataToBuffer(rawData);
      const frame = unpackScreenFrame(buf);
      if (frame) {
        this.callbacks.onPhoneScreenFrame?.(frame);
      }
    });

    ws.on('close', () => {
      this.phoneScreenSockets.delete(ws);
    });

    ws.on('error', () => {
      this.phoneScreenSockets.delete(ws);
    });
  }

  private handlePcScreenWsConnection(ws: WebSocket, req: IncomingMessage): void {
    this.bindScreenSocket(ws, req);
    this.pcScreenSockets.add(ws);
    this.updatePcScreenSubscribers();

    ws.on('message', (rawData) => {
      try {
        const text = typeof rawData === 'string' ? rawData : rawDataToBuffer(rawData).toString('utf8');
        const msg = JSON.parse(text) as Partial<PcScreenQualityMessage>;
        if (
          msg &&
          msg.type === 'pc_screen_quality' &&
          (msg.quality === 'normal' || msg.quality === 'low')
        ) {
          this.pcScreenStreamer?.setQuality(msg.quality);
        }
      } catch {
        // 不正 JSON は無視
      }
    });

    ws.on('close', () => {
      this.pcScreenSockets.delete(ws);
      this.updatePcScreenSubscribers();
    });

    ws.on('error', () => {
      this.pcScreenSockets.delete(ws);
      this.updatePcScreenSubscribers();
    });
  }

  private handleWsConnection(ws: WebSocket, req: IncomingMessage): void {
    const remoteIp = extractRemoteIp(req.socket.remoteAddress);
    const deviceId = this.requestDevice.get(req) ?? this.authenticateRequest(req)?.deviceId;
    if (!deviceId) {
      ws.close();
      return;
    }
    this.activeSockets.add(ws);
    this.socketDevice.set(ws, deviceId);
    let sockets = this.deviceSockets.get(deviceId);
    if (!sockets) {
      sockets = new Set<WebSocket>();
      this.deviceSockets.set(deviceId, sockets);
    }
    sockets.add(ws);
    const keepalive = { lastInboundAt: Date.now(), pingSentAt: null, nextPingInMs: null } as {
      lastInboundAt: number;
      pingSentAt: number | null;
      nextPingInMs: number | null;
    };
    this.socketKeepalive.set(ws, keepalive);
    this.ensureKeepaliveTimer();
    this.callbacks.onWsConnected?.(remoteIp, deviceId);

    ws.on('message', (rawData) => {
      // 閉じる途中に届いた分も、解除済みの端末からは受け付けない
      if (!this.isSocketDevicePaired(ws)) return;
      keepalive.lastInboundAt = Date.now();
      keepalive.pingSentAt = null;
      try {
        const text = typeof rawData === 'string' ? rawData : rawData.toString('utf8');
        const msg = JSON.parse(text) as WsMessage;
        if (msg?.type === 'ping') {
          const next = msg.nextPingInMs;
          keepalive.nextPingInMs = typeof next === 'number' && next >= 1_000 ? next : null;
        }
        this.handleWsMessage(
          msg,
          remoteIp,
          (replyText) => {
            if (ws.readyState === WebSocket.OPEN) {
              ws.send(replyText);
            }
          },
          deviceId
        );
      } catch {
        // 不正 JSON メッセージは無視
      }
    });

    ws.on('close', () => {
      this.activeSockets.delete(ws);
      this.stopKeepaliveTimerIfIdle();
      this.releaseDeviceSocket(ws, deviceId, true);
    });

    ws.on('error', () => {
      this.activeSockets.delete(ws);
      this.stopKeepaliveTimerIfIdle();
      this.releaseDeviceSocket(ws, deviceId, false);
    });
  }

  /** 端末の WebSocket を台帳から外し、その端末の最後の 1 本だったときだけ切断を知らせる */
  private releaseDeviceSocket(ws: WebSocket, deviceId: string, notify: boolean): void {
    const sockets = this.deviceSockets.get(deviceId);
    if (!sockets) return;
    sockets.delete(ws);
    if (sockets.size > 0) return;
    this.deviceSockets.delete(deviceId);
    if (notify) {
      this.callbacks.onWsDisconnected?.(deviceId);
    }
  }

  private handleWsMessage(
    msg: WsMessage,
    remoteIp: string | null,
    reply?: (rawText: string) => void,
    deviceId?: string
  ): void {
    if (!msg || typeof msg !== 'object' || typeof msg.type !== 'string') return;

    switch (msg.type) {
      case 'hello': {
        this.security.updatePairedDeviceNetwork(
          {
            androidPort: typeof msg.androidPort === 'number' ? msg.androidPort : undefined,
            lastLanIp:
              (msg.transport === 'lan' || msg.transport === 'tethering') &&
              remoteIp !== RELAY_VIRTUAL_HOST
                ? remoteIp
                : undefined
          },
          deviceId
        );
        this.callbacks.onWsHello?.(msg, remoteIp, deviceId);
        break;
      }
      case 'network_status': {
        this.security.updatePairedDeviceNetwork(
          {
            lastLanIp:
              (msg.transport === 'lan' || msg.transport === 'tethering') &&
              remoteIp !== RELAY_VIRTUAL_HOST
                ? remoteIp
                : undefined
          },
          deviceId
        );
        this.callbacks.onWsNetworkStatus?.(msg, remoteIp, deviceId);
        break;
      }
      case 'photo_added': {
        if (msg.item && typeof msg.item.id === 'string') {
          this.callbacks.onWsPhotoAdded?.(msg.item, deviceId);
        }
        break;
      }
      case 'open_url': {
        if (typeof msg.url === 'string' && isValidHttpUrl(msg.url)) {
          void this.callbacks.onOpenUrl?.(msg.url, deviceId);
        }
        break;
      }
      case 'ping': {
        const pong: WsMessage = {
          type: 'pong',
          ts: typeof msg.ts === 'number' ? msg.ts : Date.now()
        };
        reply?.(JSON.stringify(pong));
        break;
      }
      case 'pong': {
        // キープアライブ応答を受理
        break;
      }
      case 'clipboard_sync': {
        if (
          msg.kind === 'text' &&
          typeof msg.text === 'string' &&
          Buffer.byteLength(msg.text, 'utf8') <= CLIPBOARD_TEXT_MAX_BYTES
        ) {
          const hash =
            typeof msg.hash === 'string' && /^[0-9a-f]{64}$/i.test(msg.hash)
              ? msg.hash.toLowerCase()
              : hashClipboardText(msg.text);
          const origin: ClipboardOrigin = msg.origin === 'pc' ? 'pc' : 'android';
          const ts = typeof msg.ts === 'number' ? msg.ts : Date.now();
          void this.callbacks.onClipboardText?.({ text: msg.text, hash, origin, ts, deviceId });
        }
        break;
      }
      case 'notification_posted': {
        if (
          typeof msg.key === 'string' &&
          msg.key.length > 0 &&
          typeof msg.appName === 'string' &&
          typeof msg.title === 'string' &&
          typeof msg.text === 'string'
        ) {
          this.callbacks.onNotificationPosted?.(msg, deviceId);
        }
        break;
      }
      case 'notification_removed': {
        if (typeof msg.key === 'string' && msg.key.length > 0) {
          this.callbacks.onNotificationRemoved?.(msg, deviceId);
        }
        break;
      }
      case 'device_status': {
        if (typeof msg.batteryLevel === 'number' && typeof msg.isCharging === 'boolean') {
          this.callbacks.onDeviceStatus?.(msg, deviceId);
        }
        break;
      }
      case 'presentation_state': {
        if (typeof msg.active === 'boolean' && deviceId) {
          this.callbacks.onPresentationState?.(msg.active, deviceId);
        }
        break;
      }
      case 'remote_input': {
        if (isValidRemoteInput(msg)) {
          if (msg.action === 'power' && !this.security.getSettings().allowRemotePowerControl) {
            break;
          }
          void Promise.resolve(this.callbacks.onRemoteInput?.(msg, deviceId)).catch((err: unknown) => {
            console.error('[LinkFlow] remote_input error:', err);
            const rawMsg = err instanceof Error ? err.message : 'リモコン入力の実行に失敗しました';
            const message = rawMsg.slice(0, 200);
            const errorPayload: WsMessage = { type: 'remote_input_error', message };
            reply?.(JSON.stringify(errorPayload));
          });
        }
        break;
      }
      case 'phone_screen_state': {
        if (
          typeof msg.active === 'boolean' &&
          typeof msg.width === 'number' &&
          Number.isFinite(msg.width) &&
          typeof msg.height === 'number' &&
          Number.isFinite(msg.height)
        ) {
          this.callbacks.onPhoneScreenState?.(
            {
              type: 'phone_screen_state',
              active: msg.active,
              width: msg.width,
              height: msg.height,
              reason: typeof msg.reason === 'string' ? msg.reason : null
            },
            deviceId
          );
        }
        break;
      }
    }
  }

  private async handleHttpRequest(req: IncomingMessage, res: ServerResponse): Promise<void> {
    const pathname = this.getRequestPathname(req);
    const method = req.method?.toUpperCase() ?? 'GET';

    try {
      // 1. 無認証エンドポイント: GET /api/health
      if (method === 'GET' && pathname === '/api/health') {
        const identity = this.security.getOrCreateIdentity();
        const body: HealthResponse = {
          service: 'linkflow',
          role: 'pc',
          deviceId: identity.pcId,
          deviceName: identity.pcName,
          protocolVersion: PROTOCOL_VERSION
        };
        sendJson(res, 200, body);
        return;
      }

      // 2. pairToken 認証エンドポイント: POST /api/pair
      if (method === 'POST' && pathname === '/api/pair') {
        await this.handlePair(req, res);
        return;
      }

      // 3. これ以降はすべて Authorization: Bearer <authToken> 必須（ペアリング済みのどの端末のトークンでもよい）
      const device = this.authenticateRequest(req);
      if (!device) {
        sendUnauthorized(res);
        return;
      }
      const deviceId = device.deviceId;

      if (method === 'POST' && pathname === '/api/upload') {
        await transferActivity.run(() => this.handleUpload(req, res, deviceId));
        return;
      }

      if (method === 'POST' && pathname === '/api/open-url') {
        await this.handleOpenUrl(req, res, deviceId);
        return;
      }

      if (method === 'POST' && pathname === '/api/clipboard') {
        await this.handleClipboard(req, res, deviceId);
        return;
      }

      if (method === 'POST' && pathname === '/api/remote-input') {
        await this.handleRemoteInput(req, res, deviceId);
        return;
      }

      if (method === 'GET' && pathname === '/api/screen/pc/frame') {
        await this.handleGetPcScreenFrame(req, res);
        return;
      }

      sendJson(res, 404, { error: 'not_found' });
    } catch (err) {
      if (err instanceof Error && err.message === 'PAYLOAD_TOO_LARGE') {
        sendJson(res, 413, { error: 'payload_too_large' });
        return;
      }
      sendJson(res, 500, { error: 'internal_error' });
    }
  }

  private async handlePair(req: IncomingMessage, res: ServerResponse): Promise<void> {
    const raw = await readBodyBuffer(req, 1024 * 64);
    let parsed: Partial<PairRequest>;
    try {
      parsed = JSON.parse(raw.toString('utf8')) as Partial<PairRequest>;
    } catch {
      sendJson(res, 400, { error: 'invalid_json' });
      return;
    }

    if (
      typeof parsed.pairToken !== 'string' ||
      typeof parsed.deviceId !== 'string' ||
      !parsed.deviceId ||
      typeof parsed.deviceName !== 'string' ||
      !parsed.deviceName ||
      typeof parsed.androidPort !== 'number' ||
      !Number.isInteger(parsed.androidPort) ||
      parsed.androidPort < 1 ||
      parsed.androidPort > 65535 ||
      typeof parsed.androidCertFingerprint !== 'string' ||
      !isValidCertFingerprint(parsed.androidCertFingerprint)
    ) {
      sendJson(res, 400, { error: 'invalid_pair_payload' });
      return;
    }

    const phoneKey = parsed.pairKey === undefined ? null : parsePairKey(parsed.pairKey);
    if (parsed.pairKey !== undefined && !phoneKey) {
      sendJson(res, 400, { error: 'invalid_pair_payload' });
      return;
    }

    if (!this.security.consumePairToken(parsed.pairToken)) {
      sendUnauthorized(res);
      return;
    }

    // 最大 5 台。6 台目は分かりやすいエラーで断る（既に登録済みの端末の再ペアリングは通す）
    if (!this.security.canPairDevice(parsed.deviceId)) {
      const limit = new PairedDeviceLimitError();
      sendJson(res, 409, { error: limit.code, message: limit.message });
      return;
    }

    const identity = this.security.getOrCreateIdentity();
    const authToken = this.security.generateAuthToken();
    const remoteIp = extractRemoteIp(req.socket.remoteAddress);
    // 中継経由（ループバック）のときは LAN の IP が分からないので保存しない
    const viaLoopback = isLoopbackAddress(req.socket.remoteAddress);

    const paired: PairedDeviceInfo = {
      deviceId: parsed.deviceId,
      deviceName: parsed.deviceName,
      androidPort: parsed.androidPort,
      androidCertFingerprint: parsed.androidCertFingerprint,
      lastLanIp: viaLoopback ? null : remoteIp,
      authToken,
      pairedAt: Date.now()
    };

    try {
      this.security.savePairedDevice(paired);
    } catch (err) {
      if (err instanceof PairedDeviceLimitError) {
        sendJson(res, 409, { error: err.code, message: err.message });
        return;
      }
      throw err;
    }
    // 同じ端末の再ペアリングなら、前の鍵で開いた接続は閉じる
    this.disconnectDevice(paired.deviceId);
    this.callbacks.onPaired?.(paired, viaLoopback ? null : remoteIp);

    const response: PairResponse = {
      authToken,
      pcId: identity.pcId,
      pcName: identity.pcName
    };
    sendJson(res, 200, phoneKey ? buildPairProof(raw, phoneKey, response, identity) : response);
  }

  private async handleUpload(
    req: IncomingMessage,
    res: ServerResponse,
    deviceId?: string
  ): Promise<void> {
    const rawHeaderId = req.headers['x-transfer-id'];
    const transferId =
      typeof rawHeaderId === 'string' && rawHeaderId.trim() ? rawHeaderId.trim() : crypto.randomUUID();

    const rawFileNameHeader = req.headers['x-file-name'];
    const rawFileNameStr = Array.isArray(rawFileNameHeader) ? rawFileNameHeader[0] : rawFileNameHeader;
    const decodedFileName = rawFileNameStr ? safeDecodeURIComponent(rawFileNameStr) : 'file.bin';

    const rawMimeHeader = req.headers['x-mime-type'];
    const mimeType =
      (Array.isArray(rawMimeHeader) ? rawMimeHeader[0] : rawMimeHeader) ?? 'application/octet-stream';

    const kind = normalizeTransferKind(req.headers['x-transfer-kind']);

    const rawScanRequestId = req.headers['x-scan-request-id'];
    const rawScanStr = Array.isArray(rawScanRequestId) ? rawScanRequestId[0] : rawScanRequestId;
    const scanRequestId =
      typeof rawScanStr === 'string' && rawScanStr.trim() ? rawScanStr.trim() : null;

    const data = await readBodyBuffer(req, this.maxUploadBytes);

    const result = this.transfer.saveReceivedFile({
      transferId,
      rawFileName: decodedFileName,
      mimeType,
      kind,
      data
    });

    this.callbacks.onFileReceived?.({
      transferId,
      fileName: decodedFileName,
      kind,
      size: data.length,
      scanRequestId,
      result,
      deviceId
    });

    const response: UploadResponse = {
      ok: true,
      transferId,
      savedPath: result.savedPath
    };
    sendJson(res, 200, response);
  }

  private async handleOpenUrl(
    req: IncomingMessage,
    res: ServerResponse,
    deviceId?: string
  ): Promise<void> {
    const raw = await readBodyBuffer(req, 1024 * 64);
    let parsed: { url?: unknown };
    try {
      parsed = JSON.parse(raw.toString('utf8')) as { url?: unknown };
    } catch {
      sendJson(res, 400, { error: 'invalid_json' });
      return;
    }

    if (typeof parsed.url !== 'string' || !isValidHttpUrl(parsed.url)) {
      sendJson(res, 400, { error: 'invalid_url' });
      return;
    }

    const validUrl = parsed.url.trim();
    await this.callbacks.onOpenUrl?.(validUrl, deviceId);

    const response: OpenUrlResponse = {
      ok: true,
      url: validUrl
    };
    sendJson(res, 200, response);
  }

  private async handleClipboard(
    req: IncomingMessage,
    res: ServerResponse,
    deviceId?: string
  ): Promise<void> {
    const rawContentType = req.headers['content-type'];
    const contentType = (Array.isArray(rawContentType) ? rawContentType[0] : rawContentType ?? '').toLowerCase();

    if (contentType.startsWith('image/png')) {
      const data = await readBodyBuffer(req, CLIPBOARD_IMAGE_MAX_BYTES);
      if (data.length === 0) {
        sendJson(res, 400, { error: 'empty_image' });
        return;
      }

      const rawHashHeader = req.headers['x-clipboard-hash'];
      const hashHeader = Array.isArray(rawHashHeader) ? rawHashHeader[0] : rawHashHeader;
      if (hashHeader !== undefined && !/^[0-9a-f]{64}$/i.test(hashHeader.trim())) {
        sendJson(res, 400, { error: 'invalid_hash' });
        return;
      }
      const hash = hashHeader ? hashHeader.trim().toLowerCase() : hashClipboardBuffer(data);

      const rawOriginHeader = req.headers['x-clipboard-origin'];
      const originHeader = (Array.isArray(rawOriginHeader) ? rawOriginHeader[0] : rawOriginHeader)?.trim();
      const origin: ClipboardOrigin = originHeader === 'pc' ? 'pc' : 'android';

      await this.callbacks.onClipboardImage?.({
        pngBuffer: data,
        hash,
        origin,
        ts: Date.now(),
        deviceId
      });

      const response: ClipboardResponse = { ok: true, hash };
      sendJson(res, 200, response);
      return;
    }

    if (contentType.includes('application/json')) {
      const raw = await readBodyBuffer(req, CLIPBOARD_TEXT_MAX_BYTES + 4096);
      let parsed: { kind?: unknown; text?: unknown; hash?: unknown; origin?: unknown };
      try {
        parsed = JSON.parse(raw.toString('utf8')) as {
          kind?: unknown;
          text?: unknown;
          hash?: unknown;
          origin?: unknown;
        };
      } catch {
        sendJson(res, 400, { error: 'invalid_json' });
        return;
      }

      if (
        parsed.kind !== 'text' ||
        typeof parsed.text !== 'string' ||
        Buffer.byteLength(parsed.text, 'utf8') > CLIPBOARD_TEXT_MAX_BYTES
      ) {
        sendJson(res, 400, { error: 'invalid_clipboard_payload' });
        return;
      }

      const hash =
        typeof parsed.hash === 'string' && /^[0-9a-f]{64}$/i.test(parsed.hash)
          ? parsed.hash.toLowerCase()
          : hashClipboardText(parsed.text);
      const origin: ClipboardOrigin = parsed.origin === 'pc' ? 'pc' : 'android';

      await this.callbacks.onClipboardText?.({
        text: parsed.text,
        hash,
        origin,
        ts: Date.now(),
        deviceId
      });

      const response: ClipboardResponse = { ok: true, hash };
      sendJson(res, 200, response);
      return;
    }

    sendJson(res, 400, { error: 'unsupported_content_type' });
  }

  private async handleRemoteInput(
    req: IncomingMessage,
    res: ServerResponse,
    deviceId?: string
  ): Promise<void> {
    const raw = await readBodyBuffer(req, 64 * 1024);
    let parsed: unknown;
    try {
      parsed = JSON.parse(raw.toString('utf8')) as unknown;
    } catch {
      sendJson(res, 400, { error: 'invalid_json' });
      return;
    }

    if (!isValidRemoteInput(parsed)) {
      sendJson(res, 400, { error: 'invalid_remote_input' });
      return;
    }

    if (parsed.action === 'power' && !this.security.getSettings().allowRemotePowerControl) {
      sendJson(res, 403, { error: 'power_control_disabled' });
      return;
    }

    try {
      await this.callbacks.onRemoteInput?.(parsed, deviceId);
    } catch (err) {
      if (err instanceof RemotePowerControlDisabledError) {
        sendJson(res, 403, { error: 'power_control_disabled' });
        return;
      }
      throw err;
    }

    sendJson(res, 200, { ok: true });
  }

  private async handleGetPcScreenFrame(req: IncomingMessage, res: ServerResponse): Promise<void> {
    if (!this.pcScreenStreamer) {
      sendJson(res, 503, { error: 'screen_capture_unavailable' });
      return;
    }

    let quality: ScreenQuality = 'normal';
    try {
      const parsed = new URL(req.url ?? '/api/screen/pc/frame', 'https://localhost');
      if (parsed.searchParams.get('quality') === 'low') {
        quality = 'low';
      }
    } catch {
      quality = 'normal';
    }

    const frame = await this.pcScreenStreamer.captureSingleFrame(quality);
    if (!frame) {
      sendJson(res, 503, { error: 'screen_capture_unavailable' });
      return;
    }

    res.writeHead(200, {
      'Content-Type': 'image/jpeg',
      'Content-Length': String(frame.jpegBuffer.length),
      'X-Screen-Width': String(frame.width),
      'X-Screen-Height': String(frame.height)
    });
    res.end(frame.jpegBuffer);
  }
}
