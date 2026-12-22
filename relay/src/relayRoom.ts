import { DurableObject } from 'cloudflare:workers';
import type { FeedbackEnv } from './feedback';
import {
  ENTITLEMENT_HEADER,
  canReuseStored,
  entitlementRequiredResponse,
  getEntitlementMode,
  isStoredEntitlementValid,
  parseEntitlementHeader,
  verifyEntitlement,
  type EntitlementEnv,
  type StoredEntitlement,
} from './entitlement';
import {
  MAX_PAYLOAD_BYTES,
  PAIR_ROOM_LIFETIME_MS,
  PAIR_ROOM_MAX_BYTES,
  formatRelayStatus,
  peerRoleOf,
  sha256Hex,
  validateWsParams,
  type RelayPurpose,
  type RelayRole,
} from './protocol';

export interface RelayEnv extends EntitlementEnv, FeedbackEnv {
  RELAY_ROOM: DurableObjectNamespace;
}

interface SocketAttachment {
  role: RelayRole;
  authHash: string;
  /** 'pair' はペアリング専用の短い部屋（省略時は通常の部屋） */
  purpose?: RelayPurpose;
  /** ペアリング用の部屋で、このソケットから中継した合計バイト数 */
  bytes?: number;
  replaced?: boolean;
  closed?: boolean;
}

function jsonError(status: number, error: string): Response {
  return new Response(JSON.stringify({ ok: false, error }), {
    status,
    headers: { 'content-type': 'application/json; charset=utf-8' },
  });
}

/**
 * LinkFlow 1対1 ルーム用 Durable Object（WebSocket Hibernation API 利用）
 * - 無料枠節約のため 'ping' -> 'pong' は自動応答（DO を起こさない）
 * - ルームがアクティブな間は初回接続時の authProof SHA-256 ハッシュと一致する接続のみ許可
 * - バイナリメッセージは無改変で相手 role へ転送（最大 2 MiB）
 */
export class RelayRoom extends DurableObject<RelayEnv> {
  constructor(ctx: DurableObjectState, env: RelayEnv) {
    super(ctx, env);
    // 無料枠節約: クライアントからのテキスト 'ping' に対し DO を起床させず 'pong' を返す
    this.ctx.setWebSocketAutoResponse(new WebSocketRequestResponsePair('ping', 'pong'));
  }

  async fetch(request: Request): Promise<Response> {
    if (request.method !== 'GET') {
      return jsonError(405, 'method not allowed');
    }

    const url = new URL(request.url);
    const validated = validateWsParams(url, request.headers.get('Authorization'));
    if (!validated.ok) {
      return jsonError(validated.status, validated.error);
    }

    const upgradeHeader = request.headers.get('Upgrade');
    if (upgradeHeader?.toLowerCase() !== 'websocket') {
      return jsonError(426, 'Upgrade: websocket required');
    }

    if (validated.purpose === 'pair') {
      // ペアリング用の部屋は資格を問わない代わりに、最初の接続から一定時間で閉じる
      const now = Date.now();
      const expiresAt = await this.ctx.storage.get<number>('pairExpiresAt');
      if (expiresAt !== undefined && now > expiresAt) {
        return jsonError(410, 'pair room expired');
      }
      if (expiresAt === undefined) {
        const next = now + PAIR_ROOM_LIFETIME_MS;
        await this.ctx.storage.put('pairExpiresAt', next);
        await this.ctx.storage.setAlarm(next);
      }
    } else {
      // 利用資格の確認（off のときは何も触らない）
      const denied = await this.checkEntitlement(request, validated.role);
      if (denied) {
        return denied;
      }
    }

    const authHash = await sha256Hex(validated.authProof);
    const activeSockets = this.getActiveSockets();

    if (activeSockets.length > 0) {
      const firstAtt = this.readAttachment(activeSockets[0]);
      const boundHash =
        firstAtt?.authHash ?? (await this.ctx.storage.get<string>('authHash'));
      if (boundHash && boundHash !== authHash) {
        return jsonError(403, 'forbidden: authProof mismatch');
      }
    } else {
      // 全接続が切れて空のルームなら現在の authHash で束縛し直す
      await this.ctx.storage.put('authHash', authHash);
    }

    // 同じ role の既存ソケットがあれば 1000 (replaced) で閉じる
    for (const existing of this.getActiveSockets(validated.role)) {
      const att = this.readAttachment(existing);
      if (att) {
        try {
          existing.serializeAttachment({ ...att, replaced: true });
        } catch {
          // 既に閉じている場合は無視
        }
      }
      try {
        existing.close(1000, 'replaced');
      } catch {
        // 既に閉じている場合は無視
      }
    }

    const pair = new WebSocketPair();
    const client = pair[0];
    const server = pair[1];

    this.ctx.acceptWebSocket(server, [validated.role]);
    server.serializeAttachment({
      role: validated.role,
      authHash,
      ...(validated.purpose === 'pair' ? { purpose: 'pair' as const, bytes: 0 } : {}),
    } satisfies SocketAttachment);

    const peerRole = peerRoleOf(validated.role);
    const peers = this.getActiveSockets(peerRole);
    const peerOnline = peers.length > 0;

    // 接続直後に自身の相手在室状態を通知し、相手側にもオンラインを通知する
    this.sendStatusSafe(server, peerOnline);
    if (peerOnline) {
      for (const peer of peers) {
        this.sendStatusSafe(peer, true);
      }
    }

    return new Response(null, { status: 101, webSocket: client });
  }

  async webSocketMessage(
    ws: WebSocket,
    message: string | ArrayBuffer,
  ): Promise<void> {
    const att = this.readAttachment(ws);
    if (!att || att.replaced || att.closed) {
      return;
    }

    if (typeof message === 'string') {
      // 通常は setWebSocketAutoResponse で処理されるが、直接呼び出し時のフォールバック
      if (message === 'ping') {
        try {
          ws.send('pong');
        } catch {
          // 無視
        }
      }
      return;
    }

    if (message.byteLength > MAX_PAYLOAD_BYTES) {
      try {
        ws.close(1009, 'payload too large');
      } catch {
        // 無視
      }
      await this.handleDisconnect(ws);
      return;
    }

    if (att.purpose === 'pair') {
      // ペアリング用の部屋は、無料の中継として使われないよう量を絞る
      const bytes = (att.bytes ?? 0) + message.byteLength;
      if (bytes > PAIR_ROOM_MAX_BYTES) {
        try {
          ws.close(1008, 'pair room limit');
        } catch {
          // 無視
        }
        await this.handleDisconnect(ws);
        return;
      }
      try {
        ws.serializeAttachment({ ...att, bytes });
      } catch {
        // 無視
      }
    }

    const peerRole = peerRoleOf(att.role);
    const peers = this.getActiveSockets(peerRole);
    if (peers.length === 0) {
      // 相手不在時はドロップする
      return;
    }

    for (const peer of peers) {
      try {
        peer.send(message);
      } catch {
        // 相手側が既に切断されていた場合は後続の close/error で処理される
      }
    }
  }

  /** ペアリング用の部屋の期限。残っている接続を閉じて、部屋の記録を消す */
  async alarm(): Promise<void> {
    for (const ws of this.getActiveSockets()) {
      const att = this.readAttachment(ws);
      if (att) {
        try {
          ws.serializeAttachment({ ...att, closed: true });
        } catch {
          // 無視
        }
      }
      try {
        ws.close(1000, 'pair room expired');
      } catch {
        // 無視
      }
    }
    await this.ctx.storage.deleteAll();
  }

  async webSocketClose(
    ws: WebSocket,
    _code: number,
    _reason: string,
    _wasClean: boolean,
  ): Promise<void> {
    await this.handleDisconnect(ws);
  }

  async webSocketError(ws: WebSocket, _error: unknown): Promise<void> {
    await this.handleDisconnect(ws);
  }

  /**
   * 利用資格を確認する。通さない場合は 402 を返し、通す場合は null。
   * - android: ヘッダーの資格を確かめ、有効なら部屋に覚える
   * - pc: 部屋に有効な資格があるときだけ通す
   * log モードは結果を件数だけ console に出して常に通す（値は出さない）
   */
  private async checkEntitlement(
    request: Request,
    role: RelayRole,
  ): Promise<Response | null> {
    const mode = getEntitlementMode(this.env);
    if (mode === 'off') {
      return null;
    }
    const now = Date.now();
    let ok = false;
    let kind = 'none';
    if (role === 'android') {
      const req = parseEntitlementHeader(request.headers.get(ENTITLEMENT_HEADER));
      if (req) {
        kind = req.kind;
        const stored = await this.ctx.storage.get<StoredEntitlement>('entitlement');
        if (await canReuseStored(stored, req, now)) {
          ok = true;
        } else {
          const verified = await verifyEntitlement(this.env, req);
          if (verified) {
            await this.ctx.storage.put('entitlement', verified);
            ok = true;
          }
        }
      }
    } else {
      const stored = await this.ctx.storage.get<StoredEntitlement>('entitlement');
      if (stored) kind = stored.kind;
      ok = isStoredEntitlementValid(stored, now);
    }
    if (mode === 'log') {
      console.log(`entitlement[log] role=${role} kind=${kind} result=${ok ? 'ok' : 'denied'}`);
      return null;
    }
    return ok ? null : entitlementRequiredResponse();
  }

  private readAttachment(ws: WebSocket): SocketAttachment | null {
    try {
      return ws.deserializeAttachment() as SocketAttachment | null;
    } catch {
      return null;
    }
  }

  private getActiveSockets(role?: RelayRole): WebSocket[] {
    const sockets = role ? this.ctx.getWebSockets(role) : this.ctx.getWebSockets();
    return sockets.filter((ws) => {
      const att = this.readAttachment(ws);
      return !att?.replaced && !att?.closed;
    });
  }

  private sendStatusSafe(ws: WebSocket, peerOnline: boolean): void {
    try {
      ws.send(formatRelayStatus(peerOnline));
    } catch {
      // 切断中の送信エラーは無視
    }
  }

  private async handleDisconnect(ws: WebSocket): Promise<void> {
    const att = this.readAttachment(ws);
    if (!att || att.closed) {
      return;
    }

    try {
      ws.serializeAttachment({ ...att, closed: true });
    } catch {
      // 無視
    }

    const remainingSameRole = this.getActiveSockets(att.role).filter((s) => s !== ws);
    const peerRole = peerRoleOf(att.role);
    const remainingPeers = this.getActiveSockets(peerRole).filter((s) => s !== ws);

    if (!att.replaced && remainingSameRole.length === 0 && remainingPeers.length > 0) {
      for (const peer of remainingPeers) {
        this.sendStatusSafe(peer, false);
      }
    }

    const remainingAll = this.getActiveSockets().filter((s) => s !== ws);
    if (remainingAll.length === 0) {
      await this.ctx.storage.delete('authHash');
    }
  }
}
