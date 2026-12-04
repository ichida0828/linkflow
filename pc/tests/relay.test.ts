import crypto from 'node:crypto';
import fs from 'node:fs';
import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import { afterEach, describe, expect, it } from 'vitest';
import { WebSocket, WebSocketServer, type RawData } from 'ws';
import { AndroidHttpsClient, RELAY_VIRTUAL_HOST } from '../electron/client';
import { packScreenFrame, unpackScreenFrame } from '../electron/protocol';
import {
  deriveRelayCredentials,
  packRelayChunkFrame,
  packRelayFrame,
  packRelayJsonFrame,
  RELAY_DIRECTION_ANDROID_TO_PC,
  RELAY_DIRECTION_PC_TO_ANDROID,
  RELAY_FRAME_TYPES,
  RELAY_HTTP_CHUNK_MAX_BYTES,
  RelayCipher,
  unpackRelayChunkPayload,
  unpackRelayFrame
} from '../electron/relayCrypto';
import {
  buildRelayWsUrl,
  checkRelayHealth,
  RelayTunnelClient
} from '../electron/relayTunnel';
import { generateSelfSignedCert, SecurityManager } from '../electron/security';
import { LinkFlowServer } from '../electron/server';
import { TransferManager } from '../electron/transfer';

function createTempDir(prefix: string): string {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

function waitForCondition(predicate: () => boolean, timeoutMs = 4000): Promise<void> {
  const startedAt = Date.now();
  return new Promise((resolve, reject) => {
    const timer = setInterval(() => {
      if (predicate()) {
        clearInterval(timer);
        resolve();
        return;
      }
      if (Date.now() - startedAt > timeoutMs) {
        clearInterval(timer);
        reject(new Error('条件待機がタイムアウトしました'));
      }
    }, 15);
  });
}

function rawDataToBuffer(raw: RawData): Buffer {
  if (Buffer.isBuffer(raw)) return raw;
  if (Array.isArray(raw)) return Buffer.concat(raw);
  return Buffer.from(raw);
}

interface MockRelayRoom {
  authHash: string | null;
  pc: WebSocket | null;
  android: WebSocket | null;
}

/**
 * テスト用のインプロセス WebSocket 中継サーバー（Cloudflare Workers DO 互換プロトコル）。
 */
async function startMockRelayServer(): Promise<{
  baseUrl: string;
  pingCount: () => number;
  getRoomPeers: (roomId: string) => { pc: boolean; android: boolean };
  close: () => Promise<void>;
}> {
  const rooms = new Map<string, MockRelayRoom>();
  let pings = 0;

  const notifyStatus = (room: MockRelayRoom) => {
    const pcOnline = Boolean(room.pc && room.pc.readyState === WebSocket.OPEN);
    const androidOnline = Boolean(room.android && room.android.readyState === WebSocket.OPEN);
    if (pcOnline) {
      room.pc!.send(JSON.stringify({ relay: 'status', peerOnline: androidOnline }));
    }
    if (androidOnline) {
      room.android!.send(JSON.stringify({ relay: 'status', peerOnline: pcOnline }));
    }
  };

  const server = http.createServer((req, res) => {
    const url = new URL(req.url ?? '/', 'http://127.0.0.1');
    if (req.method === 'GET' && url.pathname === '/health') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ ok: true, service: 'linkflow-relay', version: 1 }));
      return;
    }
    res.writeHead(404);
    res.end();
  });

  const wss = new WebSocketServer({ noServer: true });

  server.on('upgrade', (req, socket, head) => {
    const url = new URL(req.url ?? '/', 'http://127.0.0.1');
    if (url.pathname !== '/ws') {
      socket.write('HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n');
      socket.destroy();
      return;
    }
    const roomId = url.searchParams.get('room') ?? '';
    const role = url.searchParams.get('role') ?? '';
    if (!/^[0-9a-f]{64}$/.test(roomId) || (role !== 'pc' && role !== 'android')) {
      socket.write('HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n');
      socket.destroy();
      return;
    }
    const authHeader = req.headers.authorization ?? '';
    const match = /^Bearer\s+([0-9a-f]{64})$/i.exec(authHeader.trim());
    if (!match) {
      socket.write('HTTP/1.1 401 Unauthorized\r\nConnection: close\r\n\r\n');
      socket.destroy();
      return;
    }
    const authHash = crypto.createHash('sha256').update(match[1].toLowerCase()).digest('hex');
    let room = rooms.get(roomId);
    if (!room) {
      room = { authHash, pc: null, android: null };
      rooms.set(roomId, room);
    } else if (room.authHash && room.authHash !== authHash) {
      socket.write('HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n');
      socket.destroy();
      return;
    } else if (!room.authHash) {
      room.authHash = authHash;
    }

    wss.handleUpgrade(req, socket, head, (ws) => {
      const currentRoom = room!;
      const old = role === 'pc' ? currentRoom.pc : currentRoom.android;
      if (old && old.readyState === WebSocket.OPEN) {
        old.close(1000, 'replaced');
      }
      if (role === 'pc') {
        currentRoom.pc = ws;
      } else {
        currentRoom.android = ws;
      }

      notifyStatus(currentRoom);

      ws.on('message', (raw, isBinary) => {
        if (!isBinary) {
          const text = rawDataToBuffer(raw).toString('utf8');
          if (text === 'ping') {
            pings += 1;
            if (ws.readyState === WebSocket.OPEN) ws.send('pong');
          }
          return;
        }
        const buf = rawDataToBuffer(raw);
        if (buf.length > 2 * 1024 * 1024) {
          ws.close(1009, 'too_large');
          return;
        }
        const target = role === 'pc' ? currentRoom.android : currentRoom.pc;
        if (target && target.readyState === WebSocket.OPEN) {
          target.send(buf, { binary: true });
        }
      });

      ws.on('close', () => {
        if (role === 'pc' && currentRoom.pc === ws) {
          currentRoom.pc = null;
        } else if (role === 'android' && currentRoom.android === ws) {
          currentRoom.android = null;
        }
        if (!currentRoom.pc && !currentRoom.android) {
          currentRoom.authHash = null;
        }
        notifyStatus(currentRoom);
      });
    });
  });

  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve));
  const port = (server.address() as { port: number }).port;

  return {
    baseUrl: `http://127.0.0.1:${port}`,
    pingCount: () => pings,
    getRoomPeers: (roomId: string) => {
      const r = rooms.get(roomId);
      return {
        pc: Boolean(r?.pc && r.pc.readyState === WebSocket.OPEN),
        android: Boolean(r?.android && r.android.readyState === WebSocket.OPEN)
      };
    },
    close: async () => {
      for (const r of rooms.values()) {
        try {
          r.pc?.terminate();
        } catch {
          // ignore
        }
        try {
          r.android?.terminate();
        } catch {
          // ignore
        }
      }
      await new Promise<void>((resolve) => wss.close(() => resolve()));
      await new Promise<void>((resolve) => server.close(() => resolve()));
    }
  };
}

describe('relay: E2E 暗号・リプレイ防止・トンネル多重化・直結昇格テスト', () => {
  const cleanups: Array<() => Promise<void> | void> = [];

  afterEach(async () => {
    while (cleanups.length > 0) {
      const fn = cleanups.pop()!;
      await fn();
    }
  });

  it('固定互換テストベクタ（roomId / authProof / e2eKey / AES-GCM 暗号化・復号）が 100% 一致する', () => {
    const authToken = '0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef';
    const creds = deriveRelayCredentials(authToken);

    expect(creds.roomId).toBe(
      '4ea1e7f8b70a81b2748474da836f955f6316da8d20c0eebbbe4d152a38222898'
    );
    expect(creds.authProof).toBe(
      'fbceaea115f460641a4b7b2ddfab821b0630fa4756209b4828997cf12c297465'
    );
    expect(creds.e2eKey.toString('hex')).toBe(
      '5278e29cabe2ef7018433bfd42b13638a002fe94c80cd3e89e1a80aace8c6ba8'
    );

    const pcCipher = new RelayCipher({
      e2eKey: creds.e2eKey,
      localDirection: RELAY_DIRECTION_PC_TO_ANDROID
    });
    const androidCipher = new RelayCipher({
      e2eKey: creds.e2eKey,
      localDirection: RELAY_DIRECTION_ANDROID_TO_PC
    });

    const fixedNonce = Buffer.from('00112233445566778899aabb', 'hex');
    const plaintext = Buffer.from('hello-linkflow-e2e', 'utf8');
    const packet = pcCipher.encrypt(plaintext, fixedNonce);

    expect(packet.toString('hex')).toBe(
      '010000112233445566778899aabbebdaddefb02cfe65cb4546302d7e541a972f1242104186f39bead38d5db5a71ddde6'
    );

    const decrypted = androidCipher.decrypt(packet);
    expect(decrypted.toString('utf8')).toBe('hello-linkflow-e2e');
  });

  it('リプレイ攻撃・改ざん・方向不一致・バージョン不一致・不正フレームをすべて拒否する', () => {
    const { e2eKey } = deriveRelayCredentials('ab'.repeat(32));
    const pcCipher = new RelayCipher({
      e2eKey,
      localDirection: RELAY_DIRECTION_PC_TO_ANDROID,
      sessionPrefix: Buffer.from([0x10, 0x20, 0x30, 0x40])
    });
    const androidCipher = new RelayCipher({
      e2eKey,
      localDirection: RELAY_DIRECTION_ANDROID_TO_PC,
      sessionPrefix: Buffer.from([0xaa, 0xbb, 0xcc, 0xdd])
    });

    const pkt1 = pcCipher.encrypt(Buffer.from('msg-1', 'utf8'));
    const pkt2 = pcCipher.encrypt(Buffer.from('msg-2', 'utf8'));
    const pkt3 = pcCipher.encrypt(Buffer.from('msg-3', 'utf8'));

    // 1. 順序通りの復号は成功
    expect(androidCipher.decrypt(pkt1).toString('utf8')).toBe('msg-1');

    // 2. 同一パケットのリプレイは拒否
    expect(() => androidCipher.decrypt(pkt1)).toThrow();

    // 3. counter=3 を先に受け取った後、過去の counter=2 はリプレイとして拒否
    expect(androidCipher.decrypt(pkt3).toString('utf8')).toBe('msg-3');
    expect(() => androidCipher.decrypt(pkt2)).toThrow();

    // 4. 改ざんパケット（末尾タグ改変・ヘッダ改変・暗号文改変）は拒否しカウンタを汚染しない
    const pkt4 = pcCipher.encrypt(Buffer.from('msg-4', 'utf8'));
    const tamperedTag = Buffer.from(pkt4);
    tamperedTag[tamperedTag.length - 1] ^= 0xff;
    expect(() => androidCipher.decrypt(tamperedTag)).toThrow();

    const tamperedBody = Buffer.from(pkt4);
    tamperedBody[14] ^= 0x01;
    expect(() => androidCipher.decrypt(tamperedBody)).toThrow();

    // 改ざん拒否後でも正規の pkt4 は受理される（カウンタ非汚染の確認）
    expect(androidCipher.decrypt(pkt4).toString('utf8')).toBe('msg-4');

    // 5. 方向不一致（PC 送信パケットを PC 側が復号）は拒否
    const pkt5 = pcCipher.encrypt(Buffer.from('wrong-dir', 'utf8'));
    expect(() => pcCipher.decrypt(pkt5)).toThrow();

    // 6. バージョン不一致は拒否
    const pkt6 = pcCipher.encrypt(Buffer.from('bad-ver', 'utf8'));
    pkt6[0] = 0x02;
    expect(() => androidCipher.decrypt(pkt6)).toThrow();

    // 7. 内部フレーム・チャンクの pack/unpack
    const wsRaw = packRelayFrame(RELAY_FRAME_TYPES.WS_JSON, Buffer.from('{"type":"ping"}', 'utf8'));
    const wsUnpacked = unpackRelayFrame(wsRaw);
    expect(wsUnpacked.frameType).toBe(RELAY_FRAME_TYPES.WS_JSON);
    expect(wsUnpacked.payload.toString('utf8')).toBe('{"type":"ping"}');

    const chunkPayload = Buffer.from('chunk-data');
    const chunkFrame = packRelayChunkFrame(RELAY_FRAME_TYPES.HTTP_REQ_CHUNK, 'req-123', chunkPayload);
    const unpackedFrame = unpackRelayFrame(chunkFrame);
    expect(unpackedFrame.frameType).toBe(RELAY_FRAME_TYPES.HTTP_REQ_CHUNK);
    const unpackedChunk = unpackRelayChunkPayload(unpackedFrame.payload);
    expect(unpackedChunk.id).toBe('req-123');
    expect(unpackedChunk.chunk).toEqual(chunkPayload);
    expect(() =>
      packRelayChunkFrame(
        RELAY_FRAME_TYPES.HTTP_REQ_CHUNK,
        'too-big',
        Buffer.alloc(RELAY_HTTP_CHUNK_MAX_BYTES + 1)
      )
    ).toThrow();
  });

  it('インプロセス WS モック中継経由で WS メッセージ・1.2 MiB 双方向 HTTP・画面フレーム・直結昇格切断が動作する', async () => {
    const relayServer = await startMockRelayServer();
    cleanups.push(() => relayServer.close());

    // /health 疎通チェック
    const health = await checkRelayHealth(relayServer.baseUrl);
    expect(health.ok).toBe(true);
    expect(health.latencyMs).toBeGreaterThanOrEqual(0);

    // PC 側サーバー＆セキュリティ構築
    const tempRoot = createTempDir('linkflow-relay-int-');
    const storageDir = path.join(tempRoot, 'store');
    const photosDir = path.join(tempRoot, 'photos');
    const downloadsDir = path.join(tempRoot, 'downloads');

    const security = new SecurityManager({
      storageDir,
      pcName: 'TEST-PC-RELAY',
      safeStorageOverride: null,
      defaultSettings: { photosDir, downloadsDir }
    });
    const identity = security.getOrCreateIdentity();
    const authToken = security.generateAuthToken();
    const androidCert = generateSelfSignedCert('android-relay');
    security.savePairedDevice({
      deviceId: 'android-relay-1',
      deviceName: 'Xperia Relay',
      androidPort: 51821,
      androidCertFingerprint: androidCert.certFingerprint,
      lastLanIp: null,
      authToken,
      pairedAt: Date.now()
    });

    const receivedUrls: string[] = [];
    const receivedFiles: Array<{ fileName: string; size: number; savedPath: string }> = [];
    const transfer = new TransferManager(() => security.getSettings(), {
      copyImageToClipboard: () => false,
      showNotification: () => {}
    });

    const server = new LinkFlowServer({
      port: 0,
      host: '127.0.0.1',
      security,
      transfer,
      callbacks: {
        onOpenUrl: (url) => {
          receivedUrls.push(url);
        },
        onFileReceived: (info) => {
          receivedFiles.push({
            fileName: info.fileName,
            size: info.size,
            savedPath: info.result.savedPath
          });
        }
      }
    });
    cleanups.push(async () => {
      await server.stop();
      fs.rmSync(tempRoot, { recursive: true, force: true });
    });

    const localPort = await server.start();

    const receivedScreenCtrls: Array<{ action: string; quality?: string }> = [];
    let peerOnlineObserved = false;

    const tunnel = new RelayTunnelClient({
      relayUrl: relayServer.baseUrl,
      authToken,
      localPcPort: localPort,
      pcCertFingerprint: identity.certFingerprint,
      pingIntervalMs: 80,
      initialBackoffMs: 50,
      maxBackoffMs: 200,
      onPeerOnlineChange: (online) => {
        peerOnlineObserved = online;
      },
      onWsJson: (rawText) => {
        server.dispatchExternalWsMessage(rawText);
      },
      onPcScreenControl: (ctrl) => {
        receivedScreenCtrls.push(ctrl);
      }
    });
    cleanups.push(() => tunnel.stop('idle'));

    server.setRelaySender((rawText) => tunnel.sendWsJson(rawText));

    const client = new AndroidHttpsClient({
      expectedCertFingerprint: androidCert.certFingerprint,
      authToken
    });
    client.setRelayRequester((params) => tunnel.sendHttpRequest(params));

    tunnel.start();
    await waitForCondition(() => tunnel.isWsOpen());
    expect(tunnel.getState()).toBe('waiting_peer');

    // ping -> pong 確認
    await waitForCondition(() => relayServer.pingCount() >= 1);

    // Android モックピアをリレーに接続
    const { roomId, authProof, e2eKey } = deriveRelayCredentials(authToken);
    const androidRelayWsUrl = buildRelayWsUrl(relayServer.baseUrl, roomId).replace(
      'role=pc',
      'role=android'
    );
    const androidCipher = new RelayCipher({
      e2eKey,
      localDirection: RELAY_DIRECTION_ANDROID_TO_PC
    });

    const androidWs = new WebSocket(androidRelayWsUrl, {
      headers: { Authorization: `Bearer ${authProof}` }
    });
    await new Promise<void>((resolve, reject) => {
      androidWs.once('open', () => resolve());
      androidWs.once('error', reject);
    });
    cleanups.push(() => {
      if (androidWs.readyState === WebSocket.OPEN) androidWs.close();
    });

    await waitForCondition(() => peerOnlineObserved && tunnel.isConnected());
    expect(tunnel.getState()).toBe('connected');

    // Android 側でリレー受信（WS_JSON, PC_SCREEN_FRAME, 1.2 MiB HTTP_REQ_*）を処理するハンドラ
    const androidReceivedWsMessages: unknown[] = [];
    const androidReceivedScreenFrames: Buffer[] = [];
    const androidInboundHttp = new Map<
      string,
      { method: string; path: string; headers: Record<string, string>; chunks: Buffer[] }
    >();
    const androidUploadedPayloads: Buffer[] = [];
    const androidOutboundPending = new Map<
      string,
      {
        started: boolean;
        status: number;
        chunks: Buffer[];
        resolve: (res: { status: number; body: Buffer }) => void;
        reject: (err: Error) => void;
      }
    >();

    androidWs.on('message', (raw, isBinary) => {
      if (!isBinary) return;
      const plain = androidCipher.decrypt(rawDataToBuffer(raw));
      const frame = unpackRelayFrame(plain);

      if (frame.frameType === RELAY_FRAME_TYPES.WS_JSON) {
        androidReceivedWsMessages.push(JSON.parse(frame.payload.toString('utf8')));
      } else if (frame.frameType === RELAY_FRAME_TYPES.PC_SCREEN_FRAME) {
        androidReceivedScreenFrames.push(frame.payload);
      } else if (frame.frameType === RELAY_FRAME_TYPES.HTTP_RES_START) {
        const s = JSON.parse(frame.payload.toString('utf8')) as { id: string; status: number };
        const pending = androidOutboundPending.get(s.id);
        if (pending) {
          pending.started = true;
          pending.status = s.status;
        }
      } else if (frame.frameType === RELAY_FRAME_TYPES.HTTP_RES_CHUNK) {
        const c = unpackRelayChunkPayload(frame.payload);
        androidOutboundPending.get(c.id)?.chunks.push(c.chunk);
      } else if (frame.frameType === RELAY_FRAME_TYPES.HTTP_RES_END) {
        const e = JSON.parse(frame.payload.toString('utf8')) as { id: string };
        const pending = androidOutboundPending.get(e.id);
        if (pending && pending.started) {
          androidOutboundPending.delete(e.id);
          pending.resolve({ status: pending.status, body: Buffer.concat(pending.chunks) });
        }
      } else if (frame.frameType === RELAY_FRAME_TYPES.HTTP_ERR) {
        const err = JSON.parse(frame.payload.toString('utf8')) as { id: string; message: string };
        const pending = androidOutboundPending.get(err.id);
        if (pending) {
          androidOutboundPending.delete(err.id);
          pending.reject(new Error(err.message));
        }
      } else if (frame.frameType === RELAY_FRAME_TYPES.HTTP_REQ_START) {
        const start = JSON.parse(frame.payload.toString('utf8')) as {
          id: string;
          method: string;
          path: string;
          headers: Record<string, string>;
        };
        androidInboundHttp.set(start.id, {
          method: start.method,
          path: start.path,
          headers: start.headers,
          chunks: []
        });
      } else if (frame.frameType === RELAY_FRAME_TYPES.HTTP_REQ_CHUNK) {
        const { id, chunk } = unpackRelayChunkPayload(frame.payload);
        androidInboundHttp.get(id)?.chunks.push(chunk);
      } else if (frame.frameType === RELAY_FRAME_TYPES.HTTP_REQ_END) {
        const { id } = JSON.parse(frame.payload.toString('utf8')) as { id: string };
        const req = androidInboundHttp.get(id);
        androidInboundHttp.delete(id);
        if (!req) return;

        const fullBody = Buffer.concat(req.chunks);
        androidUploadedPayloads.push(fullBody);

        // 1.2 MiB のチャンク分割レスポンスを返送するテスト用ケースも含む
        const resBody =
          req.path === '/api/upload'
            ? Buffer.from(
                JSON.stringify({
                  ok: true,
                  transferId: req.headers['X-Transfer-Id'] ?? 'tx-relay',
                  savedPath: '/storage/emulated/0/Download/big-1.2mb.bin'
                }),
                'utf8'
              )
            : crypto.randomBytes(Math.floor(1.2 * 1024 * 1024));

        androidWs.send(
          androidCipher.encrypt(
            packRelayJsonFrame(RELAY_FRAME_TYPES.HTTP_RES_START, {
              id,
              status: 200,
              headers: { 'content-type': 'application/json' },
              contentLength: resBody.length
            })
          ),
          { binary: true }
        );
        for (let off = 0; off < resBody.length; off += RELAY_HTTP_CHUNK_MAX_BYTES) {
          androidWs.send(
            androidCipher.encrypt(
              packRelayChunkFrame(
                RELAY_FRAME_TYPES.HTTP_RES_CHUNK,
                id,
                resBody.subarray(off, off + RELAY_HTTP_CHUNK_MAX_BYTES)
              )
            ),
            { binary: true }
          );
        }
        androidWs.send(
          androidCipher.encrypt(packRelayJsonFrame(RELAY_FRAME_TYPES.HTTP_RES_END, { id })),
          { binary: true }
        );
      }
    });

    // 1. WS メッセージ双方向疎通（PC -> Android, Android -> PC）
    expect(server.sendWsOpenUrl('https://example.com/from-pc')).toBe(true);
    await waitForCondition(() => androidReceivedWsMessages.length >= 1);
    expect(androidReceivedWsMessages[0]).toEqual({
      type: 'open_url',
      url: 'https://example.com/from-pc'
    });

    androidWs.send(
      androidCipher.encrypt(
        packRelayJsonFrame(RELAY_FRAME_TYPES.WS_JSON, {
          type: 'open_url',
          url: 'https://example.com/from-android'
        })
      ),
      { binary: true }
    );
    await waitForCondition(() => receivedUrls.includes('https://example.com/from-android'));

    // 2. PC_SCREEN_CTRL -> PC_SCREEN_FRAME 疎通
    androidWs.send(
      androidCipher.encrypt(
        packRelayJsonFrame(RELAY_FRAME_TYPES.PC_SCREEN_CTRL, { action: 'start', quality: 'low' })
      ),
      { binary: true }
    );
    await waitForCondition(() => receivedScreenCtrls.length === 1);
    expect(receivedScreenCtrls[0]).toEqual({ action: 'start', quality: 'low' });

    const sampleScreenFrame = packScreenFrame(720, 405, Buffer.from([0xff, 0xd8, 0x01, 0xff, 0xd9]));
    expect(tunnel.sendPcScreenFrame(sampleScreenFrame)).toBe(true);
    await waitForCondition(() => androidReceivedScreenFrames.length === 1);
    const unpackedScreen = unpackScreenFrame(androidReceivedScreenFrames[0]);
    expect(unpackedScreen?.width).toBe(720);
    expect(unpackedScreen?.height).toBe(405);

    // 3. PC -> Android へ 1.2 MiB 分割 HTTP アップロード（RELAY_VIRTUAL_HOST 経由）
    const payload1200k = crypto.randomBytes(Math.floor(1.2 * 1024 * 1024));
    const uploadRes = await client.uploadBuffer(RELAY_VIRTUAL_HOST, 51821, {
      buffer: payload1200k,
      fileName: 'big-1.2mb.bin',
      mimeType: 'application/octet-stream',
      kind: 'file',
      transferId: 'tx-relay-1200k'
    });
    expect(uploadRes.ok).toBe(true);
    expect(uploadRes.transferId).toBe('tx-relay-1200k');
    expect(androidUploadedPayloads).toHaveLength(1);
    expect(Buffer.compare(androidUploadedPayloads[0], payload1200k)).toBe(0);

    // 4. Android -> PC へ 1.2 MiB 分割 HTTP アップロード（ローカルピンニング済み HTTPS ループバック検証）
    const androidToPcReqId = 'req-android-upload-1200k';
    const androidResPromise = new Promise<{ status: number; body: Buffer }>((resolve, reject) => {
      androidOutboundPending.set(androidToPcReqId, {
        started: false,
        status: 0,
        chunks: [],
        resolve,
        reject
      });
    });

    androidWs.send(
      androidCipher.encrypt(
        packRelayJsonFrame(RELAY_FRAME_TYPES.HTTP_REQ_START, {
          id: androidToPcReqId,
          method: 'POST',
          path: '/api/upload',
          headers: {
            Authorization: `Bearer ${authToken}`,
            'Content-Type': 'application/octet-stream',
            'X-Transfer-Id': 'tx-a2p-1200k',
            'X-File-Name': encodeURIComponent('from-android-1.2mb.bin'),
            'X-Mime-Type': 'application/octet-stream',
            'X-Transfer-Kind': 'file'
          },
          contentLength: payload1200k.length
        })
      ),
      { binary: true }
    );
    for (let off = 0; off < payload1200k.length; off += RELAY_HTTP_CHUNK_MAX_BYTES) {
      androidWs.send(
        androidCipher.encrypt(
          packRelayChunkFrame(
            RELAY_FRAME_TYPES.HTTP_REQ_CHUNK,
            androidToPcReqId,
            payload1200k.subarray(off, off + RELAY_HTTP_CHUNK_MAX_BYTES)
          )
        ),
        { binary: true }
      );
    }
    androidWs.send(
      androidCipher.encrypt(
        packRelayJsonFrame(RELAY_FRAME_TYPES.HTTP_REQ_END, { id: androidToPcReqId })
      ),
      { binary: true }
    );

    const androidRes = await androidResPromise;
    expect(androidRes.status).toBe(200);
    const parsedUploadRes = JSON.parse(androidRes.body.toString('utf8')) as {
      ok: boolean;
      transferId: string;
      savedPath: string;
    };
    expect(parsedUploadRes.ok).toBe(true);
    expect(parsedUploadRes.transferId).toBe('tx-a2p-1200k');
    expect(receivedFiles).toHaveLength(1);
    expect(receivedFiles[0].size).toBe(payload1200k.length);
    expect(Buffer.compare(fs.readFileSync(receivedFiles[0].savedPath), payload1200k)).toBe(0);

    // 5. 直結 WS 接続（昇格）時にリレーを即切断することの検証
    const directWs = new WebSocket(`wss://127.0.0.1:${localPort}/ws`, {
      rejectUnauthorized: false,
      headers: { Authorization: `Bearer ${authToken}` }
    });
    await new Promise<void>((resolve, reject) => {
      directWs.once('open', () => resolve());
      directWs.once('error', reject);
    });
    cleanups.push(() => {
      if (directWs.readyState === WebSocket.OPEN) directWs.close();
    });

    if (server.hasActiveWsClient) {
      tunnel.stop('idle');
    }
    await waitForCondition(() => !relayServer.getRoomPeers(roomId).pc);
    expect(tunnel.isConnected()).toBe(false);
    expect(tunnel.getState()).toBe('idle');
  });

  it('ローカルループバック転送は pcCertFingerprint 不一致時にピンニング拒否し HTTP_ERR を返す', async () => {
    const relayServer = await startMockRelayServer();
    cleanups.push(() => relayServer.close());

    const tempRoot = createTempDir('linkflow-relay-pin-');
    const security = new SecurityManager({
      storageDir: path.join(tempRoot, 'store'),
      pcName: 'TEST-PC-PIN',
      safeStorageOverride: null
    });
    const identity = security.getOrCreateIdentity();
    const authToken = security.generateAuthToken();
    const transfer = new TransferManager(() => security.getSettings());
    const server = new LinkFlowServer({ port: 0, host: '127.0.0.1', security, transfer });
    cleanups.push(async () => {
      await server.stop();
      fs.rmSync(tempRoot, { recursive: true, force: true });
    });
    const localPort = await server.start();

    const wrongFp =
      (identity.certFingerprint[0] === '0' ? '1' : '0') + identity.certFingerprint.slice(1);
    const tunnel = new RelayTunnelClient({
      relayUrl: relayServer.baseUrl,
      authToken,
      localPcPort: localPort,
      pcCertFingerprint: wrongFp
    });
    cleanups.push(() => tunnel.stop('idle'));
    tunnel.start();
    await waitForCondition(() => tunnel.isWsOpen());

    const { roomId, authProof, e2eKey } = deriveRelayCredentials(authToken);
    const androidCipher = new RelayCipher({
      e2eKey,
      localDirection: RELAY_DIRECTION_ANDROID_TO_PC
    });
    const androidWs = new WebSocket(
      buildRelayWsUrl(relayServer.baseUrl, roomId).replace('role=pc', 'role=android'),
      { headers: { Authorization: `Bearer ${authProof}` } }
    );
    await new Promise<void>((resolve, reject) => {
      androidWs.once('open', () => resolve());
      androidWs.once('error', reject);
    });
    cleanups.push(() => {
      if (androidWs.readyState === WebSocket.OPEN) androidWs.close();
    });
    await waitForCondition(() => tunnel.isConnected());

    const errPromise = new Promise<{ id: string; message: string }>((resolve) => {
      androidWs.on('message', (raw, isBinary) => {
        if (!isBinary) return;
        const plain = androidCipher.decrypt(rawDataToBuffer(raw));
        const frame = unpackRelayFrame(plain);
        if (frame.frameType === RELAY_FRAME_TYPES.HTTP_ERR) {
          resolve(JSON.parse(frame.payload.toString('utf8')));
        }
      });
    });

    androidWs.send(
      androidCipher.encrypt(
        packRelayJsonFrame(RELAY_FRAME_TYPES.HTTP_REQ_START, {
          id: 'pin-check-1',
          method: 'GET',
          path: '/api/health',
          headers: {},
          contentLength: 0
        })
      ),
      { binary: true }
    );
    androidWs.send(
      androidCipher.encrypt(
        packRelayJsonFrame(RELAY_FRAME_TYPES.HTTP_REQ_END, { id: 'pin-check-1' })
      ),
      { binary: true }
    );

    const err = await errPromise;
    expect(err.id).toBe('pin-check-1');
    expect(err.message).toContain('フィンガープリント');
  });

  it('CONNECTING 状態の途中で stop() を呼んでも uncaughtException を起こさず停止できる', async () => {
    const relayServer = await startMockRelayServer();
    cleanups.push(() => relayServer.close());

    const tunnel = new RelayTunnelClient({
      relayUrl: relayServer.baseUrl,
      authToken: '0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef',
      localPcPort: 51820,
      pcCertFingerprint: 'a'.repeat(64)
    });

    const uncaught: Error[] = [];
    const onUncaught = (err: Error) => {
      uncaught.push(err);
    };
    process.on('uncaughtException', onUncaught);
    try {
      // start() 直後（CONNECTING 中）に即 stop() を呼ぶ
      tunnel.start();
      tunnel.stop('idle');
      await new Promise((r) => setTimeout(r, 150));
      expect(uncaught).toEqual([]);
      expect(tunnel.getState()).toBe('idle');
    } finally {
      process.off('uncaughtException', onUncaught);
    }
  });
});
