import { createHash, randomBytes } from 'node:crypto';
import { afterAll, afterEach, beforeAll, describe, expect, it } from 'vitest';
import { WebSocket as WsClient, type RawData } from 'ws';
import worker, { type RelayEnv } from '../src/index';
import { startMockRelayServer, type MockRelayServer } from '../src/mockServer';
import {
  HEALTH_RESPONSE,
  MAX_PAYLOAD_BYTES,
  PAIR_ROOM_LIFETIME_MS,
  PAIR_ROOM_MAX_BYTES,
  extractBearerAuthProof,
  isValidRole,
  isValidRoomId,
  roomObjectName,
  validateWsParams,
} from '../src/protocol';
import { RelayRoom } from '../src/relayRoom';

const ROOM_A = 'a'.repeat(64);
const PROOF_1 = '1'.repeat(64);
const PROOF_2 = '2'.repeat(64);

// ---------------------------------------------------------------------------
// Cloudflare Workers / Durable Object 単体テスト用モック
// ---------------------------------------------------------------------------

class FakeWorkerWebSocket {
  readonly sent: Array<string | ArrayBuffer> = [];
  readonly acceptedTags: string[] = [];
  closed: { code: number; reason: string } | null = null;
  private attachment: unknown = null;

  send(data: string | ArrayBuffer | ArrayBufferView): void {
    if (this.closed) {
      throw new Error('socket is closed');
    }
    if (typeof data === 'string') {
      this.sent.push(data);
    } else if (data instanceof ArrayBuffer) {
      this.sent.push(data.slice(0));
    } else {
      const copy = new Uint8Array(data.byteLength);
      copy.set(new Uint8Array(data.buffer, data.byteOffset, data.byteLength));
      this.sent.push(copy.buffer);
    }
  }

  close(code = 1000, reason = ''): void {
    this.closed = { code, reason };
  }

  serializeAttachment(value: unknown): void {
    this.attachment = value;
  }

  deserializeAttachment(): unknown {
    return this.attachment;
  }
}

class FakeWebSocketPair {
  0: FakeWorkerWebSocket;
  1: FakeWorkerWebSocket;

  constructor() {
    this[0] = new FakeWorkerWebSocket();
    this[1] = new FakeWorkerWebSocket();
  }
}

class FakeWebSocketRequestResponsePair {
  constructor(
    public readonly request: string,
    public readonly response: string,
  ) {}
}

class FakeDurableObjectState {
  readonly storageMap = new Map<string, unknown>();
  autoResponsePair: FakeWebSocketRequestResponsePair | null = null;
  private readonly sockets: FakeWorkerWebSocket[] = [];

  readonly storage = {
    get: async <T = unknown>(key: string): Promise<T | undefined> => {
      return this.storageMap.get(key) as T | undefined;
    },
    put: async (key: string, value: unknown): Promise<void> => {
      this.storageMap.set(key, value);
    },
    delete: async (key: string): Promise<boolean> => {
      return this.storageMap.delete(key);
    },
    setAlarm: async (time: number): Promise<void> => {
      this.alarmAt = time;
    },
    deleteAll: async (): Promise<void> => {
      this.storageMap.clear();
    },
  };
  alarmAt: number | null = null;

  setWebSocketAutoResponse(pair: FakeWebSocketRequestResponsePair): void {
    this.autoResponsePair = pair;
  }

  acceptWebSocket(ws: FakeWorkerWebSocket, tags: string[] = []): void {
    ws.acceptedTags.push(...tags);
    this.sockets.push(ws);
  }

  getWebSockets(tag?: string): FakeWorkerWebSocket[] {
    if (!tag) {
      return [...this.sockets];
    }
    return this.sockets.filter((s) => s.acceptedTags.includes(tag));
  }
}

// ---------------------------------------------------------------------------
// 実 WebSocket クライアント用テストヘルパー
// ---------------------------------------------------------------------------

interface ConnectedClient {
  ws: WsClient;
  nextText(timeoutMs?: number): Promise<string>;
  nextBinary(timeoutMs?: number): Promise<Buffer>;
  waitForClose(timeoutMs?: number): Promise<{ code: number; reason: string }>;
  drainReceived(): { texts: string[]; binaries: Buffer[] };
}

function rawToBuf(data: RawData): Buffer {
  if (Buffer.isBuffer(data)) return data;
  if (Array.isArray(data)) return Buffer.concat(data);
  return Buffer.from(data);
}

function connectWsClient(
  url: string,
  headers?: Record<string, string>,
): Promise<ConnectedClient> {
  return new Promise((resolve, reject) => {
    const ws = new WsClient(url, { headers });
    const textQueue: string[] = [];
    const binaryQueue: Buffer[] = [];
    const textWaiters: Array<(val: string) => void> = [];
    const binaryWaiters: Array<(val: Buffer) => void> = [];
    let closedInfo: { code: number; reason: string } | null = null;
    const closeWaiters: Array<(info: { code: number; reason: string }) => void> = [];

    ws.on('message', (data, isBinary) => {
      if (!isBinary) {
        const text = rawToBuf(data).toString('utf8');
        const waiter = textWaiters.shift();
        if (waiter) waiter(text);
        else textQueue.push(text);
      } else {
        const buf = rawToBuf(data);
        const waiter = binaryWaiters.shift();
        if (waiter) waiter(buf);
        else binaryQueue.push(buf);
      }
    });

    ws.on('close', (code, reasonBuf) => {
      closedInfo = { code, reason: reasonBuf.toString('utf8') };
      while (closeWaiters.length > 0) {
        closeWaiters.shift()!(closedInfo);
      }
    });

    const onOpen = () => {
      ws.off('error', onPreOpenError);
      ws.off('unexpected-response', onUnexpected);
      resolve({
        ws,
        nextText(timeoutMs = 2000) {
          const queued = textQueue.shift();
          if (queued !== undefined) return Promise.resolve(queued);
          return new Promise((res, rej) => {
            const timer = setTimeout(
              () => rej(new Error('timeout waiting for text message')),
              timeoutMs,
            );
            textWaiters.push((val) => {
              clearTimeout(timer);
              res(val);
            });
          });
        },
        nextBinary(timeoutMs = 2000) {
          const queued = binaryQueue.shift();
          if (queued !== undefined) return Promise.resolve(queued);
          return new Promise((res, rej) => {
            const timer = setTimeout(
              () => rej(new Error('timeout waiting for binary message')),
              timeoutMs,
            );
            binaryWaiters.push((val) => {
              clearTimeout(timer);
              res(val);
            });
          });
        },
        waitForClose(timeoutMs = 2000) {
          if (closedInfo) return Promise.resolve(closedInfo);
          return new Promise((res, rej) => {
            const timer = setTimeout(
              () => rej(new Error('timeout waiting for close')),
              timeoutMs,
            );
            closeWaiters.push((info) => {
              clearTimeout(timer);
              res(info);
            });
          });
        },
        drainReceived() {
          const texts = textQueue.splice(0, textQueue.length);
          const binaries = binaryQueue.splice(0, binaryQueue.length);
          return { texts, binaries };
        },
      });
    };

    const onPreOpenError = (err: Error) => {
      reject(err);
    };

    const onUnexpected = (_req: unknown, res: { statusCode?: number }) => {
      reject(new Error(`HTTP_${res.statusCode ?? 0}`));
    };

    ws.once('open', onOpen);
    ws.once('error', onPreOpenError);
    ws.once('unexpected-response', onUnexpected);
  });
}

// ===========================================================================
// 1. プロトコル検証・Worker エントリ・RelayRoom DO 単体テスト
// ===========================================================================

describe('プロトコル検証と Worker エントリ', () => {
  const OriginalResponse = globalThis.Response;

  beforeAll(() => {
    const g = globalThis as unknown as Record<string, unknown>;
    g.WebSocketPair = FakeWebSocketPair;
    g.WebSocketRequestResponsePair = FakeWebSocketRequestResponsePair;
    // Node の Response は status 101 を拒否するためテスト中のみ 101 をラップする
    g.Response = class MockWorkerResponse {
      constructor(body?: BodyInit | null, init?: ResponseInit & { webSocket?: unknown }) {
        if (init?.status === 101) {
          return {
            status: 101,
            webSocket: init.webSocket,
            ok: false,
            headers: new Headers(init.headers),
          } as unknown as Response;
        }
        return new OriginalResponse(body, init);
      }

      static json(data: unknown, init?: ResponseInit): Response {
        return OriginalResponse.json(data, init);
      }
    };
  });

  afterAll(() => {
    const g = globalThis as unknown as Record<string, unknown>;
    g.Response = OriginalResponse;
    delete g.WebSocketPair;
    delete g.WebSocketRequestResponsePair;
  });

  it('バリデーションヘルパーが形式を厳密に検証する', () => {
    expect(isValidRoomId(ROOM_A)).toBe(true);
    expect(isValidRoomId('A'.repeat(64))).toBe(false);
    expect(isValidRoomId('a'.repeat(63))).toBe(false);
    expect(isValidRoomId(null)).toBe(false);

    expect(isValidRole('pc')).toBe(true);
    expect(isValidRole('android')).toBe(true);
    expect(isValidRole('other')).toBe(false);

    expect(extractBearerAuthProof(`Bearer ${PROOF_1}`)).toBe(PROOF_1);
    expect(extractBearerAuthProof(`bearer ${PROOF_1}`)).toBe(PROOF_1);
    expect(extractBearerAuthProof(`Bearer ${'A'.repeat(64)}`)).toBeNull();
    expect(extractBearerAuthProof(`Basic ${PROOF_1}`)).toBeNull();
    expect(extractBearerAuthProof(null)).toBeNull();
  });

  it('GET /health で期待どおりの JSON を返し、不正パス・メソッドを拒否する', async () => {
    const env = {
      RELAY_ROOM: {
        idFromName: () => {
          throw new Error('should not be called');
        },
        get: () => {
          throw new Error('should not be called');
        },
      },
    } as unknown as RelayEnv;

    const healthRes = await worker.fetch(new Request('https://relay.example/health'), env);
    expect(healthRes.status).toBe(200);
    expect(await healthRes.json()).toEqual(HEALTH_RESPONSE);

    const postRes = await worker.fetch(
      new Request('https://relay.example/health', { method: 'POST' }),
      env,
    );
    expect(postRes.status).toBe(405);

    const notFoundRes = await worker.fetch(
      new Request('https://relay.example/unknown'),
      env,
    );
    expect(notFoundRes.status).toBe(404);
  });

  it('/ws の 400 / 401 / 426 検証が DO を起こさず機能し、正常時に DO へ転送する', async () => {
    let forwardedRoomName: string | null = null;
    const state = new FakeDurableObjectState();
    const room = new RelayRoom(
      state as unknown as ConstructorParameters<typeof RelayRoom>[0],
      {} as RelayEnv,
    );

    const env = {
      RELAY_ROOM: {
        idFromName: (name: string) => {
          forwardedRoomName = name;
          return name as unknown as DurableObjectId;
        },
        get: () => ({
          fetch: (req: Request) => room.fetch(req),
        }),
      },
    } as unknown as RelayEnv;

    // 400: 不正 room
    const badRoom = await worker.fetch(
      new Request(`https://relay.example/ws?room=short&role=pc`, {
        headers: { Authorization: `Bearer ${PROOF_1}`, Upgrade: 'websocket' },
      }),
      env,
    );
    expect(badRoom.status).toBe(400);

    // 400: 不正 role
    const badRole = await worker.fetch(
      new Request(`https://relay.example/ws?room=${ROOM_A}&role=tablet`, {
        headers: { Authorization: `Bearer ${PROOF_1}`, Upgrade: 'websocket' },
      }),
      env,
    );
    expect(badRole.status).toBe(400);

    // 400: クエリに authProof が含まれる場合
    const queryProof = await worker.fetch(
      new Request(
        `https://relay.example/ws?room=${ROOM_A}&role=pc&authProof=${PROOF_1}`,
        {
          headers: { Authorization: `Bearer ${PROOF_1}`, Upgrade: 'websocket' },
        },
      ),
      env,
    );
    expect(queryProof.status).toBe(400);

    // 401: Authorization 欠落・不正
    const noAuth = await worker.fetch(
      new Request(`https://relay.example/ws?room=${ROOM_A}&role=pc`, {
        headers: { Upgrade: 'websocket' },
      }),
      env,
    );
    expect(noAuth.status).toBe(401);

    const badAuth = await worker.fetch(
      new Request(`https://relay.example/ws?room=${ROOM_A}&role=pc`, {
        headers: { Authorization: 'Bearer invalid', Upgrade: 'websocket' },
      }),
      env,
    );
    expect(badAuth.status).toBe(401);

    // 426: Upgrade ヘッダ無し
    const noUpgrade = await worker.fetch(
      new Request(`https://relay.example/ws?room=${ROOM_A}&role=pc`, {
        headers: { Authorization: `Bearer ${PROOF_1}` },
      }),
      env,
    );
    expect(noUpgrade.status).toBe(426);
    expect(forwardedRoomName).toBeNull();

    // 101: 正常転送
    const okRes = await worker.fetch(
      new Request(`https://relay.example/ws?room=${ROOM_A}&role=pc`, {
        headers: { Authorization: `Bearer ${PROOF_1}`, Upgrade: 'websocket' },
      }),
      env,
    );
    expect(okRes.status).toBe(101);
    expect(forwardedRoomName).toBe(ROOM_A);
    expect(state.autoResponsePair).toEqual({ request: 'ping', response: 'pong' });
  });

  it('RelayRoom DO: authHash 検証 (403)・peerOnline 通知・バイナリ中継・2 MiB 超過 (1009)・同 role 置換・全切断解放', async () => {
    const state = new FakeDurableObjectState();
    const room = new RelayRoom(
      state as unknown as ConstructorParameters<typeof RelayRoom>[0],
      {} as RelayEnv,
    );

    const makeReq = (role: string, proof: string) =>
      new Request(`https://relay.example/ws?room=${ROOM_A}&role=${role}`, {
        headers: { Authorization: `Bearer ${proof}`, Upgrade: 'websocket' },
      });

    // 1. PC 初回接続
    const resPc1 = await room.fetch(makeReq('pc', PROOF_1));
    expect(resPc1.status).toBe(101);
    const pc1Server = state.getWebSockets('pc')[0];
    expect(pc1Server.sent).toEqual([JSON.stringify({ relay: 'status', peerOnline: false })]);

    // 期待される authHash が storage に保存されている
    const expectedHash1 = createHash('sha256').update(PROOF_1, 'utf8').digest('hex');
    expect(state.storageMap.get('authHash')).toBe(expectedHash1);

    // 2. 別 authProof で Android 接続を試みると 403
    const resHijack = await room.fetch(makeReq('android', PROOF_2));
    expect(resHijack.status).toBe(403);

    // 3. 同一 authProof で Android 接続 -> 双方へ peerOnline: true
    const resAnd1 = await room.fetch(makeReq('android', PROOF_1));
    expect(resAnd1.status).toBe(101);
    const and1Server = state.getWebSockets('android')[0];
    expect(and1Server.sent).toEqual([JSON.stringify({ relay: 'status', peerOnline: true })]);
    expect(pc1Server.sent.at(-1)).toBe(
      JSON.stringify({ relay: 'status', peerOnline: true }),
    );

    // 4. ping フォールバック応答
    await room.webSocketMessage(pc1Server as unknown as WebSocket, 'ping');
    expect(pc1Server.sent.at(-1)).toBe('pong');

    // 5. 双方向バイナリ無改変中継
    const pktPcToAnd = new Uint8Array([1, 0, 2, 3, 255]).buffer;
    await room.webSocketMessage(pc1Server as unknown as WebSocket, pktPcToAnd);
    expect(new Uint8Array(and1Server.sent.at(-1) as ArrayBuffer)).toEqual(
      new Uint8Array([1, 0, 2, 3, 255]),
    );

    const pktAndToPc = new Uint8Array([1, 1, 9, 8, 7]).buffer;
    await room.webSocketMessage(and1Server as unknown as WebSocket, pktAndToPc);
    expect(new Uint8Array(pc1Server.sent.at(-1) as ArrayBuffer)).toEqual(
      new Uint8Array([1, 1, 9, 8, 7]),
    );

    // 6. 同一 role (pc2) 置換: pc1 が 1000 (replaced) で閉じ、後から pc1 の close が来ても android に peerOnline: false を送らない
    const resPc2 = await room.fetch(makeReq('pc', PROOF_1));
    expect(resPc2.status).toBe(101);
    expect(pc1Server.closed).toEqual({ code: 1000, reason: 'replaced' });
    const pc2Server = state.getWebSockets('pc')[1];
    expect(pc2Server.sent).toEqual([JSON.stringify({ relay: 'status', peerOnline: true })]);

    const andSentCountBeforeOldClose = and1Server.sent.length;
    await room.webSocketClose(pc1Server as unknown as WebSocket, 1000, 'replaced', true);
    expect(and1Server.sent.length).toBe(andSentCountBeforeOldClose);

    // 7. 2 MiB ちょうどは転送成功、2 MiB + 1 は 1009 切断
    const exactLimit = new Uint8Array(MAX_PAYLOAD_BYTES).buffer;
    await room.webSocketMessage(pc2Server as unknown as WebSocket, exactLimit);
    expect((and1Server.sent.at(-1) as ArrayBuffer).byteLength).toBe(MAX_PAYLOAD_BYTES);

    const overLimit = new Uint8Array(MAX_PAYLOAD_BYTES + 1).buffer;
    await room.webSocketMessage(pc2Server as unknown as WebSocket, overLimit);
    expect(pc2Server.closed).toEqual({ code: 1009, reason: 'payload too large' });
    expect(and1Server.sent.at(-1)).toBe(
      JSON.stringify({ relay: 'status', peerOnline: false }),
    );

    // 8. 相手不在時のバイナリ送信は無視（エラー・返信なし）
    const andSentBeforeDrop = and1Server.sent.length;
    await room.webSocketMessage(
      and1Server as unknown as WebSocket,
      new Uint8Array([1, 1, 0]).buffer,
    );
    expect(and1Server.sent.length).toBe(andSentBeforeDrop);

    // 9. 全員切断後に authHash が解放され、別 authProof でも再接続できる
    await room.webSocketClose(and1Server as unknown as WebSocket, 1000, 'bye', true);
    expect(state.storageMap.has('authHash')).toBe(false);

    const resNewUser = await room.fetch(makeReq('pc', PROOF_2));
    expect(resNewUser.status).toBe(101);
  });

  describe('ペアリング用の部屋（purpose=pair）', () => {
    it('不正な purpose は 400、pair は受け付けて部屋の名前を分ける', () => {
      const bad = validateWsParams(
        new URL(`https://relay.example/ws?room=${ROOM_A}&role=pc&purpose=x`),
        `Bearer ${PROOF_1}`,
      );
      expect(bad).toMatchObject({ ok: false, status: 400 });
      const ok = validateWsParams(
        new URL(`https://relay.example/ws?room=${ROOM_A}&role=pc&purpose=pair`),
        `Bearer ${PROOF_1}`,
      );
      expect(ok).toMatchObject({ ok: true, purpose: 'pair' });
      const normal = validateWsParams(
        new URL(`https://relay.example/ws?room=${ROOM_A}&role=pc`),
        `Bearer ${PROOF_1}`,
      );
      expect(normal).toMatchObject({ ok: true, purpose: 'session' });
      expect(roomObjectName(ROOM_A, 'pair')).toBe(`pair:${ROOM_A}`);
      expect(roomObjectName(ROOM_A, 'session')).toBe(ROOM_A);
    });

    it('期限を設定し、量の上限を超えたら切り、期限が来たら全員閉じて記録を消す', async () => {
      const state = new FakeDurableObjectState();
      const room = new RelayRoom(
        state as unknown as ConstructorParameters<typeof RelayRoom>[0],
        {} as RelayEnv,
      );
      const req = (role: string) =>
        new Request(`https://relay.example/ws?room=${ROOM_A}&role=${role}&purpose=pair`, {
          headers: { Authorization: `Bearer ${PROOF_1}`, Upgrade: 'websocket' },
        });
      const before = Date.now();
      expect((await room.fetch(req('pc'))).status).toBe(101);
      const expiresAt = state.storageMap.get('pairExpiresAt') as number;
      expect(expiresAt).toBeGreaterThanOrEqual(before + PAIR_ROOM_LIFETIME_MS);
      expect(state.alarmAt).toBe(expiresAt);
      expect((await room.fetch(req('android'))).status).toBe(101);
      const pc = state.getWebSockets('pc')[0];
      const and = state.getWebSockets('android')[0];

      // 上限ちょうどまでは中継する
      await room.webSocketMessage(pc as unknown as WebSocket, new Uint8Array(PAIR_ROOM_MAX_BYTES).buffer);
      expect((and.sent.at(-1) as ArrayBuffer).byteLength).toBe(PAIR_ROOM_MAX_BYTES);
      // 1 バイトでも超えたら 1008 で切る
      await room.webSocketMessage(pc as unknown as WebSocket, new Uint8Array(1).buffer);
      expect(pc.closed).toEqual({ code: 1008, reason: 'pair room limit' });

      // 期限が来たら残りを閉じて記録を消す
      await room.alarm();
      expect(and.closed).toEqual({ code: 1000, reason: 'pair room expired' });
      expect(state.storageMap.size).toBe(0);
    });

    it('期限を過ぎた部屋には入れない（410）', async () => {
      const state = new FakeDurableObjectState();
      const room = new RelayRoom(
        state as unknown as ConstructorParameters<typeof RelayRoom>[0],
        {} as RelayEnv,
      );
      state.storageMap.set('pairExpiresAt', Date.now() - 1);
      const res = await room.fetch(
        new Request(`https://relay.example/ws?room=${ROOM_A}&role=android&purpose=pair`, {
          headers: { Authorization: `Bearer ${PROOF_1}`, Upgrade: 'websocket' },
        }),
      );
      expect(res.status).toBe(410);
    });
  });
});

// ===========================================================================
// 2. mockServer.ts 統合テスト（実 WebSocket 通信）
// ===========================================================================

describe('mockServer ローカル統合テスト', () => {
  let server: MockRelayServer | null = null;

  afterEach(async () => {
    if (server) {
      await server.close();
      server = null;
    }
  });

  it('GET /health と不正リクエスト (400 / 401 / 426 / 404) を正しく処理する', async () => {
    server = await startMockRelayServer();

    const healthRes = await fetch(`${server.httpUrl}/health`);
    expect(healthRes.status).toBe(200);
    expect(await healthRes.json()).toEqual(HEALTH_RESPONSE);

    const notFoundRes = await fetch(`${server.httpUrl}/other`);
    expect(notFoundRes.status).toBe(404);

    // HTTP での /ws チェック
    const httpBadRoom = await fetch(`${server.httpUrl}/ws?room=bad&role=pc`, {
      headers: { Authorization: `Bearer ${PROOF_1}` },
    });
    expect(httpBadRoom.status).toBe(400);

    const httpNoAuth = await fetch(`${server.httpUrl}/ws?room=${ROOM_A}&role=pc`);
    expect(httpNoAuth.status).toBe(401);

    const httpNoUpgrade = await fetch(`${server.httpUrl}/ws?room=${ROOM_A}&role=pc`, {
      headers: { Authorization: `Bearer ${PROOF_1}` },
    });
    expect(httpNoUpgrade.status).toBe(426);

    // WebSocket Upgrade での 400 / 401 拒否
    await expect(
      connectWsClient(`${server.wsUrl}/ws?room=bad&role=pc`, {
        Authorization: `Bearer ${PROOF_1}`,
      }),
    ).rejects.toThrow('HTTP_400');

    await expect(
      connectWsClient(`${server.wsUrl}/ws?room=${ROOM_A}&role=invalid`, {
        Authorization: `Bearer ${PROOF_1}`,
      }),
    ).rejects.toThrow('HTTP_400');

    await expect(
      connectWsClient(
        `${server.wsUrl}/ws?room=${ROOM_A}&role=pc&authProof=${PROOF_1}`,
        { Authorization: `Bearer ${PROOF_1}` },
      ),
    ).rejects.toThrow('HTTP_400');

    await expect(
      connectWsClient(`${server.wsUrl}/ws?room=${ROOM_A}&role=pc`),
    ).rejects.toThrow('HTTP_401');

    await expect(
      connectWsClient(`${server.wsUrl}/ws?room=${ROOM_A}&role=pc`, {
        Authorization: 'Bearer not-64-hex',
      }),
    ).rejects.toThrow('HTTP_401');
  });

  it('403 ルーム乗っ取り防止・peerOnline 通知・ping→pong・双方向バイナリ中継が動作する', async () => {
    server = await startMockRelayServer();

    const pc = await connectWsClient(
      `${server.wsUrl}/ws?room=${ROOM_A}&role=pc`,
      { Authorization: `Bearer ${PROOF_1}` },
    );
    expect(JSON.parse(await pc.nextText())).toEqual({
      relay: 'status',
      peerOnline: false,
    });

    // 別 authProof での参加は 403 拒否
    await expect(
      connectWsClient(`${server.wsUrl}/ws?room=${ROOM_A}&role=android`, {
        Authorization: `Bearer ${PROOF_2}`,
      }),
    ).rejects.toThrow('HTTP_403');

    // ping -> pong
    pc.ws.send('ping');
    expect(await pc.nextText()).toBe('pong');

    // 相手不在時のバイナリ送信はドロップされ、接続は維持される
    pc.ws.send(Buffer.from([0x01, 0x00, 0xaa]), { binary: true });

    // Android 接続 -> 双方へ peerOnline: true
    const android = await connectWsClient(
      `${server.wsUrl}/ws?room=${ROOM_A}&role=android`,
      { Authorization: `Bearer ${PROOF_1}` },
    );
    expect(JSON.parse(await android.nextText())).toEqual({
      relay: 'status',
      peerOnline: true,
    });
    expect(JSON.parse(await pc.nextText())).toEqual({
      relay: 'status',
      peerOnline: true,
    });

    // 双方向バイナリ無改変中継（1.5 MiB を含む）
    const largePayload = randomBytes(1.5 * 1024 * 1024);
    pc.ws.send(largePayload, { binary: true });
    const receivedByAndroid = await android.nextBinary();
    expect(receivedByAndroid.equals(largePayload)).toBe(true);

    const smallReply = Buffer.from([0x01, 0x01, 0xde, 0xad, 0xbe, 0xef]);
    android.ws.send(smallReply, { binary: true });
    const receivedByPc = await pc.nextBinary();
    expect(receivedByPc.equals(smallReply)).toBe(true);

    // Android 切断 -> PC へ peerOnline: false
    android.ws.close(1000, 'bye');
    expect(JSON.parse(await pc.nextText())).toEqual({
      relay: 'status',
      peerOnline: false,
    });

    // PC も切断 -> ルーム解放後、別 authProof で利用可能
    const pcClose = pc.waitForClose();
    pc.ws.close(1000, 'bye');
    await pcClose;

    const newPc = await connectWsClient(
      `${server.wsUrl}/ws?room=${ROOM_A}&role=pc`,
      { Authorization: `Bearer ${PROOF_2}` },
    );
    expect(JSON.parse(await newPc.nextText())).toEqual({
      relay: 'status',
      peerOnline: false,
    });
    newPc.ws.close(1000, 'done');
  });

  it('同 role 再接続で旧接続を 1000 (replaced) で閉じ、2 MiB 超過は 1009 で切断する', async () => {
    server = await startMockRelayServer();

    const pc1 = await connectWsClient(
      `${server.wsUrl}/ws?room=${ROOM_A}&role=pc`,
      { Authorization: `Bearer ${PROOF_1}` },
    );
    expect(JSON.parse(await pc1.nextText())).toEqual({
      relay: 'status',
      peerOnline: false,
    });

    const android = await connectWsClient(
      `${server.wsUrl}/ws?room=${ROOM_A}&role=android`,
      { Authorization: `Bearer ${PROOF_1}` },
    );
    expect(JSON.parse(await android.nextText())).toEqual({
      relay: 'status',
      peerOnline: true,
    });
    expect(JSON.parse(await pc1.nextText())).toEqual({
      relay: 'status',
      peerOnline: true,
    });

    // 新しい PC が同じ role で接続 -> pc1 は 1000 (replaced) で閉じる
    const pc1ClosedPromise = pc1.waitForClose();
    const pc2 = await connectWsClient(
      `${server.wsUrl}/ws?room=${ROOM_A}&role=pc`,
      { Authorization: `Bearer ${PROOF_1}` },
    );
    expect(await pc1ClosedPromise).toEqual({ code: 1000, reason: 'replaced' });
    expect(JSON.parse(await pc2.nextText())).toEqual({
      relay: 'status',
      peerOnline: true,
    });
    expect(JSON.parse(await android.nextText())).toEqual({
      relay: 'status',
      peerOnline: true,
    });

    // 少し待っても android に誤った peerOnline: false が届いていないことを確認
    await new Promise((r) => setTimeout(r, 40));
    expect(android.drainReceived().texts).toEqual([]);

    // pc2 <-> android 間で引き続き中継できる
    const pingBin = Buffer.from([1, 0, 42]);
    pc2.ws.send(pingBin, { binary: true });
    expect((await android.nextBinary()).equals(pingBin)).toBe(true);

    // 2 MiB ちょうどは転送成功
    const exact = Buffer.alloc(MAX_PAYLOAD_BYTES, 0x5a);
    pc2.ws.send(exact, { binary: true });
    const gotExact = await android.nextBinary();
    expect(gotExact.byteLength).toBe(MAX_PAYLOAD_BYTES);

    // 2 MiB + 1 bytes は 1009 で切断され、android に peerOnline: false が通知される
    const pc2ClosePromise = pc2.waitForClose();
    const tooBig = Buffer.alloc(MAX_PAYLOAD_BYTES + 1, 0x7f);
    pc2.ws.send(tooBig, { binary: true });
    const closeRes = await pc2ClosePromise;
    expect(closeRes.code).toBe(1009);
    expect(JSON.parse(await android.nextText())).toEqual({
      relay: 'status',
      peerOnline: false,
    });
    expect(android.drainReceived().binaries).toEqual([]);

    android.ws.close(1000, 'done');
  });
});
