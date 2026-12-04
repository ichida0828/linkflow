import { createHash } from 'node:crypto';
import http from 'node:http';
import type { Duplex } from 'node:stream';
import { WebSocket, WebSocketServer, type RawData } from 'ws';
import {
  HEALTH_RESPONSE,
  MAX_PAYLOAD_BYTES,
  formatRelayStatus,
  peerRoleOf,
  validateWsParams,
  type RelayRole,
} from './protocol';

interface MockSocketMeta {
  roomId: string;
  role: RelayRole;
  replaced?: boolean;
  closed?: boolean;
}

interface MockRoomState {
  authHash: string;
  pc: WebSocket | null;
  android: WebSocket | null;
}

export interface MockRelayServer {
  /** HTTP ベース URL（例: http://127.0.0.1:54321） */
  httpUrl: string;
  /** WebSocket ベース URL（例: ws://127.0.0.1:54321） */
  wsUrl: string;
  /** 待ち受けポート番号 */
  port: number;
  /** ルームの現在状態を取得する（テスト検証用） */
  getRoomStats(roomId: string): {
    pcConnected: boolean;
    androidConnected: boolean;
    authHash: string | null;
  };
  /** サーバーとすべてのアクティブ接続を終了する */
  close(): Promise<void>;
}

export interface StartMockRelayServerOptions {
  host?: string;
  port?: number;
  maxPayloadBytes?: number;
}

function sha256HexSync(input: string): string {
  return createHash('sha256').update(input, 'utf8').digest('hex');
}

function sendHttpJson(
  res: http.ServerResponse,
  status: number,
  body: unknown,
): void {
  const json = JSON.stringify(body);
  res.writeHead(status, {
    'content-type': 'application/json; charset=utf-8',
    'content-length': Buffer.byteLength(json),
  });
  res.end(json);
}

function rejectUpgrade(socket: Duplex, status: number, error: string): void {
  const reason = http.STATUS_CODES[status] ?? 'Error';
  const payload = JSON.stringify({ ok: false, error });
  socket.end(
    `HTTP/1.1 ${status} ${reason}\r\n` +
      `Content-Type: application/json; charset=utf-8\r\n` +
      `Content-Length: ${Buffer.byteLength(payload)}\r\n` +
      `Connection: close\r\n` +
      `\r\n` +
      payload,
  );
}

function rawDataToBuffer(data: RawData): Buffer {
  if (Buffer.isBuffer(data)) {
    return data;
  }
  if (Array.isArray(data)) {
    return Buffer.concat(data);
  }
  return Buffer.from(data);
}

function sendStatusSafe(ws: WebSocket | null, peerOnline: boolean): void {
  if (!ws || ws.readyState !== WebSocket.OPEN) {
    return;
  }
  try {
    ws.send(formatRelayStatus(peerOnline));
  } catch {
    // 切断直前の送信失敗は無視
  }
}

/**
 * ローカル統合テスト用の純粋 Node WebSocket 中継サーバーを起動する。
 * Cloudflare Workers + RelayRoom DO と同一のプロトコル・検証・中継ルールを実装する。
 */
export async function startMockRelayServer(
  options: StartMockRelayServerOptions = {},
): Promise<MockRelayServer> {
  const host = options.host ?? '127.0.0.1';
  const port = options.port ?? 0;
  const maxPayloadBytes = options.maxPayloadBytes ?? MAX_PAYLOAD_BYTES;

  const rooms = new Map<string, MockRoomState>();
  const socketMeta = new WeakMap<WebSocket, MockSocketMeta>();

  // ws ライブラリ側の DoS 上限は仕様上限の 2 倍にし、仕様上の 2 MiB 超過は確実に 1009 で切断する
  const wss = new WebSocketServer({
    noServer: true,
    maxPayload: maxPayloadBytes * 2,
  });

  const handleDisconnect = (ws: WebSocket): void => {
    const meta = socketMeta.get(ws);
    if (!meta || meta.closed) {
      return;
    }
    meta.closed = true;

    const room = rooms.get(meta.roomId);
    if (!room) {
      return;
    }

    if (room[meta.role] === ws) {
      room[meta.role] = null;
    }

    const peerRole = peerRoleOf(meta.role);
    const peer = room[peerRole];
    if (!meta.replaced && !room[meta.role] && peer && peer.readyState === WebSocket.OPEN) {
      sendStatusSafe(peer, false);
    }

    if (!room.pc && !room.android) {
      rooms.delete(meta.roomId);
    }
  };

  const server = http.createServer((req, res) => {
    if (req.method !== 'GET') {
      sendHttpJson(res, 405, { ok: false, error: 'method not allowed' });
      return;
    }

    const url = new URL(req.url ?? '/', `http://${req.headers.host ?? host}`);

    if (url.pathname === '/health') {
      sendHttpJson(res, 200, HEALTH_RESPONSE);
      return;
    }

    if (url.pathname === '/ws') {
      const validated = validateWsParams(url, req.headers.authorization);
      if (!validated.ok) {
        sendHttpJson(res, validated.status, { ok: false, error: validated.error });
        return;
      }
      sendHttpJson(res, 426, { ok: false, error: 'Upgrade: websocket required' });
      return;
    }

    sendHttpJson(res, 404, { ok: false, error: 'not found' });
  });

  server.on('upgrade', (req, socket, head) => {
    if (req.method !== 'GET') {
      rejectUpgrade(socket, 405, 'method not allowed');
      return;
    }

    const url = new URL(req.url ?? '/', `http://${req.headers.host ?? host}`);
    if (url.pathname !== '/ws') {
      rejectUpgrade(socket, 404, 'not found');
      return;
    }

    const validated = validateWsParams(url, req.headers.authorization);
    if (!validated.ok) {
      rejectUpgrade(socket, validated.status, validated.error);
      return;
    }

    const upgradeHeader = req.headers.upgrade;
    if (typeof upgradeHeader !== 'string' || upgradeHeader.toLowerCase() !== 'websocket') {
      rejectUpgrade(socket, 426, 'Upgrade: websocket required');
      return;
    }

    const authHash = sha256HexSync(validated.authProof);
    let room = rooms.get(validated.roomId);
    if (room && (room.pc || room.android)) {
      if (room.authHash !== authHash) {
        rejectUpgrade(socket, 403, 'forbidden: authProof mismatch');
        return;
      }
    } else {
      room = { authHash, pc: null, android: null };
      rooms.set(validated.roomId, room);
    }

    wss.handleUpgrade(req, socket, head, (ws) => {
      // handleUpgrade の間に同室・別 hash が割り込んでいないか最終確認
      const currentRoom = rooms.get(validated.roomId);
      if (!currentRoom) {
        rooms.set(validated.roomId, { authHash, pc: null, android: null });
      } else if ((currentRoom.pc || currentRoom.android) && currentRoom.authHash !== authHash) {
        ws.close(1008, 'forbidden');
        return;
      }

      const activeRoom = rooms.get(validated.roomId)!;

      // 同じ role の古いソケットがあれば 1000 (replaced) で閉じる
      const existing = activeRoom[validated.role];
      if (existing && existing !== ws) {
        const oldMeta = socketMeta.get(existing);
        if (oldMeta) {
          oldMeta.replaced = true;
        }
        activeRoom[validated.role] = null;
        try {
          existing.close(1000, 'replaced');
        } catch {
          // 無視
        }
      }

      socketMeta.set(ws, {
        roomId: validated.roomId,
        role: validated.role,
      });
      activeRoom[validated.role] = ws;

      const peerRole = peerRoleOf(validated.role);
      const peer = activeRoom[peerRole];
      const peerOnline = Boolean(peer && peer.readyState === WebSocket.OPEN);

      sendStatusSafe(ws, peerOnline);
      if (peerOnline && peer) {
        sendStatusSafe(peer, true);
      }

      ws.on('message', (data, isBinary) => {
        const meta = socketMeta.get(ws);
        if (!meta || meta.replaced || meta.closed) {
          return;
        }

        if (!isBinary) {
          const text = rawDataToBuffer(data).toString('utf8');
          if (text === 'ping' && ws.readyState === WebSocket.OPEN) {
            ws.send('pong');
          }
          return;
        }

        const buf = rawDataToBuffer(data);
        if (buf.byteLength > maxPayloadBytes) {
          try {
            ws.close(1009, 'payload too large');
          } catch {
            // 無視
          }
          handleDisconnect(ws);
          return;
        }

        const targetRoom = rooms.get(meta.roomId);
        if (!targetRoom) {
          return;
        }
        const targetPeer = targetRoom[peerRoleOf(meta.role)];
        if (!targetPeer || targetPeer.readyState !== WebSocket.OPEN) {
          return;
        }
        try {
          targetPeer.send(buf, { binary: true });
        } catch {
          // 無視
        }
      });

      ws.on('close', () => {
        handleDisconnect(ws);
      });

      ws.on('error', () => {
        handleDisconnect(ws);
      });
    });
  });

  await new Promise<void>((resolve, reject) => {
    server.once('error', reject);
    server.listen(port, host, () => {
      server.off('error', reject);
      resolve();
    });
  });

  const addr = server.address();
  if (!addr || typeof addr === 'string') {
    throw new Error('Failed to bind mock relay server address');
  }

  return {
    httpUrl: `http://${host}:${addr.port}`,
    wsUrl: `ws://${host}:${addr.port}`,
    port: addr.port,
    getRoomStats(roomId: string) {
      const room = rooms.get(roomId);
      if (!room) {
        return { pcConnected: false, androidConnected: false, authHash: null };
      }
      return {
        pcConnected: Boolean(room.pc && room.pc.readyState === WebSocket.OPEN),
        androidConnected: Boolean(
          room.android && room.android.readyState === WebSocket.OPEN,
        ),
        authHash: room.authHash,
      };
    },
    async close() {
      for (const client of wss.clients) {
        try {
          client.terminate();
        } catch {
          // 無視
        }
      }
      rooms.clear();
      await new Promise<void>((resolve) => {
        wss.close(() => {
          server.close(() => resolve());
        });
      });
    },
  };
}
