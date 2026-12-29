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
  buildRelayHello,
  deriveRelayCredentials,
  deriveRelaySessionKeys,
  packRelayChunkFrame,
  packRelayFrame,
  packRelayJsonFrame,
  RELAY_DIRECTION_ANDROID_TO_PC,
  RELAY_FRAME_TYPES,
  RELAY_HELLO_PACKET_BYTES,
  RELAY_HELLO_TYPE,
  RELAY_HTTP_CHUNK_MAX_BYTES,
  RELAY_ROLE_ANDROID,
  RELAY_ROLE_PC,
  parseRelayHello,
  RelaySession,
  type RelayRole,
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

// ===== 固定テストベクタ（Android 側 RelayCryptoTest.kt と同一の値を持つこと） =====
const VEC_AUTH_TOKEN = '0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef';
const VEC_N_PC = Buffer.from(Array.from({ length: 32 }, (_, i) => i + 0x01));
const VEC_N_ANDROID = Buffer.from(Array.from({ length: 32 }, (_, i) => i + 0x21));
const VEC_PLAINTEXT = 'hello-linkflow-e2e-v2';
const VEC_ROOM_ID = '4ea1e7f8b70a81b2748474da836f955f6316da8d20c0eebbbe4d152a38222898';
const VEC_AUTH_PROOF = 'fbceaea115f460641a4b7b2ddfab821b0630fa4756209b4828997cf12c297465';
const VEC_HELLO_MAC_KEY = '4b018a1d2294dda73b88bb770641dce42f0c1ad2c6ef1f845e7c6a8d63eaa9f3';
const VEC_BASE_KEY = '9970172e86e54769aced9ec9737ae0b07b43bb4c196f134ebeb006ef8cd4441f';
const VEC_K_PC_TO_ANDROID = '754e6bd6b9a5ab2f9ff3f67d93a0a337252492a45a109d014090b3ba4b766461';
const VEC_K_ANDROID_TO_PC = 'ae44ee314502588940e7f63be46fe0f259c816d188b0250ba8a80a7de753942b';
const VEC_HELLO_PC =
  '02f0000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f200000000000000000000000000000000000000000000000000000000000000000648af0cb1e0bc47ae825ac43805f3b0aac2e5313da522d2c6994c471f33f8f72';
const VEC_HELLO_ANDROID =
  '02f0012122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f400102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f204209a3c14a6b0d74da8c2178449f20607c19e0bd2146464a3518be74a1111548';
const VEC_DATA_PC_TO_ANDROID =
  '02000000000000000000000000013737d4435746452721a8049e72abb13a216a68c89f2478e27d3790a3f093523a75c8c00cf0';

function makeSessionPair(
  authToken: string,
  nPc?: Buffer,
  nAndroid?: Buffer
): { pc: RelaySession; android: RelaySession } {
  const creds = deriveRelayCredentials(authToken);
  return {
    pc: new RelaySession({
      helloMacKey: creds.helloMacKey,
      baseKey: creds.baseKey,
      localRole: RELAY_ROLE_PC,
      localNonce: nPc
    }),
    android: new RelaySession({
      helloMacKey: creds.helloMacKey,
      baseKey: creds.baseKey,
      localRole: RELAY_ROLE_ANDROID,
      localNonce: nAndroid
    })
  };
}

/** PC 先行のハンドシェイクを完了させる（PC: HELLO(seen=0) -> Android: 返信 -> PC: 受理して返信 -> Android: 受理） */
function handshake(pc: RelaySession, android: RelaySession): void {
  const reply = android.handleHello(pc.createHello()).reply;
  if (!reply) throw new Error('Android が返信しませんでした');
  const last = pc.handleHello(reply);
  if (!last.reply) throw new Error('PC が返信しませんでした');
  if (android.handleHello(last.reply).reply) throw new Error('Android が余計な返信を要求しました');
}

/** 中継が両方に peerOnline を送ったときのように、双方の HELLO を返信がなくなるまで配達する */
function exchangeHellos(pc: RelaySession, android: RelaySession): void {
  const toPc: Buffer[] = [android.createHello()];
  const toAndroid: Buffer[] = [pc.createHello()];
  for (let i = 0; toPc.length + toAndroid.length > 0; i += 1) {
    if (i > 10) throw new Error('ハンドシェイクが終わりません');
    const a = toAndroid.shift();
    const fromAndroid = a && android.handleHello(a).reply;
    if (fromAndroid) toPc.push(fromAndroid);
    const p = toPc.shift();
    const fromPc = p && pc.handleHello(p).reply;
    if (fromPc) toAndroid.push(fromPc);
  }
}

function isHelloPacket(buf: Buffer): boolean {
  return buf.length === RELAY_HELLO_PACKET_BYTES && buf[1] === RELAY_HELLO_TYPE;
}

/**
 * モック Android ピア用: relay status と HELLO に自動応答してハンドシェイクを完了させる。
 * データパケットの処理は呼び出し側の別リスナーが行う（その際 isHelloPacket で HELLO を除外する）。
 */
function attachMockAndroidHandshake(ws: WebSocket, session: RelaySession): void {
  ws.on('message', (raw, isBinary) => {
    const buf = rawDataToBuffer(raw);
    if (!isBinary) {
      try {
        const obj = JSON.parse(buf.toString('utf8')) as { relay?: string; peerOnline?: boolean };
        if (obj.relay === 'status') {
          if (obj.peerOnline) {
            ws.send(session.createHello(), { binary: true });
          } else {
            session.dropSession();
          }
        }
      } catch {
        // 'pong' など
      }
      return;
    }
    if (isHelloPacket(buf)) {
      const result = session.handleHello(buf);
      if (result.reply) ws.send(result.reply, { binary: true });
    }
  });
}

describe('relay: E2E 暗号・リプレイ防止・トンネル多重化・直結昇格テスト', () => {
  const cleanups: Array<() => Promise<void> | void> = [];

  afterEach(async () => {
    while (cleanups.length > 0) {
      const fn = cleanups.pop()!;
      await fn();
    }
  });

  it('固定互換テストベクタ（鍵導出・HELLO・DATA）が Android 実装と 100% 一致する', () => {
    const creds = deriveRelayCredentials(VEC_AUTH_TOKEN);

    // roomId / authProof は v1 から不変
    expect(creds.roomId).toBe(VEC_ROOM_ID);
    expect(creds.authProof).toBe(VEC_AUTH_PROOF);
    expect(creds.helloMacKey.toString('hex')).toBe(VEC_HELLO_MAC_KEY);
    expect(creds.baseKey.toString('hex')).toBe(VEC_BASE_KEY);

    const keys = deriveRelaySessionKeys(creds.baseKey, VEC_N_PC, VEC_N_ANDROID);
    expect(keys.pcToAndroid.toString('hex')).toBe(VEC_K_PC_TO_ANDROID);
    expect(keys.androidToPc.toString('hex')).toBe(VEC_K_ANDROID_TO_PC);

    // HELLO（PC: seen=0 / Android: seen=N_pc）
    expect(buildRelayHello(creds.helloMacKey, RELAY_ROLE_PC, VEC_N_PC, null).toString('hex')).toBe(
      VEC_HELLO_PC
    );
    expect(
      buildRelayHello(creds.helloMacKey, RELAY_ROLE_ANDROID, VEC_N_ANDROID, VEC_N_PC).toString('hex')
    ).toBe(VEC_HELLO_ANDROID);
    expect(VEC_HELLO_PC.length / 2).toBe(99);

    // DATA（PC -> Android, counter=1）
    const { pc, android } = makeSessionPair(VEC_AUTH_TOKEN, VEC_N_PC, VEC_N_ANDROID);
    handshake(pc, android);
    const packet = pc.encrypt(Buffer.from(VEC_PLAINTEXT, 'utf8'));
    expect(packet.toString('hex')).toBe(VEC_DATA_PC_TO_ANDROID);
    expect(android.decrypt(Buffer.from(VEC_DATA_PC_TO_ANDROID, 'hex')).toString('utf8')).toBe(
      VEC_PLAINTEXT
    );
  });

  it('HELLO の検証: 不正 MAC・role 違い・長さ違い・版違いを例外なく無視する', () => {
    const creds = deriveRelayCredentials(VEC_AUTH_TOKEN);
    const { pc, android } = makeSessionPair(VEC_AUTH_TOKEN, VEC_N_PC, VEC_N_ANDROID);
    const good = pc.createHello();

    // 正常
    const parsed = parseRelayHello(creds.helloMacKey, good, RELAY_ROLE_PC);
    expect(parsed?.nonce.equals(VEC_N_PC)).toBe(true);
    expect(parsed?.seenPeerNonce.equals(Buffer.alloc(32))).toBe(true);

    // MAC 改ざん
    const badMac = Buffer.from(good);
    badMac[badMac.length - 1] ^= 0x01;
    expect(android.handleHello(badMac).valid).toBe(false);
    // 本文改ざん（nonce 書き換え）
    const badBody = Buffer.from(good);
    badBody[10] ^= 0x01;
    expect(android.handleHello(badBody).valid).toBe(false);
    // 別の authToken の MAC
    const other = deriveRelayCredentials('ab'.repeat(32));
    const foreign = buildRelayHello(other.helloMacKey, RELAY_ROLE_PC, VEC_N_PC, null);
    expect(android.handleHello(foreign).valid).toBe(false);
    // role 違い（自分と同じ role の HELLO = 反射攻撃）
    expect(pc.handleHello(good).valid).toBe(false);
    // 長さ違い
    expect(android.handleHello(good.subarray(0, 98)).valid).toBe(false);
    expect(android.handleHello(Buffer.concat([good, Buffer.from([0])])).valid).toBe(false);
    // 版違い
    const v1 = Buffer.from(good);
    v1[0] = 0x01;
    expect(android.handleHello(v1).valid).toBe(false);

    // 不正 HELLO を何度受けても未確立のまま
    expect(android.isEstablished).toBe(false);
    expect(android.handleHello(good).valid).toBe(true);
    // 返事ではない HELLO だけでは確立しない
    expect(android.isEstablished).toBe(false);
    handshake(pc, android);
    expect(android.isEstablished).toBe(true);
  });

  it('ハンドシェイクは片側先行・逆順・同時のいずれでも有限回で終了し、同じ鍵に到達する', () => {
    const token = VEC_AUTH_TOKEN;

    // 経路を模したキュー: 各送信 HELLO を相手に配送し、返信が出なくなるまで繰り返す
    const run = (first: 'pc' | 'android' | 'both') => {
      const { pc, android } = makeSessionPair(token);
      const toPc: Buffer[] = [];
      const toAndroid: Buffer[] = [];
      if (first === 'pc' || first === 'both') toAndroid.push(pc.createHello());
      if (first === 'android' || first === 'both') toPc.push(android.createHello());
      let rounds = 0;
      while (toPc.length > 0 || toAndroid.length > 0) {
        rounds += 1;
        expect(rounds).toBeLessThan(10);
        const a = toAndroid.shift();
        if (a) {
          const r = android.handleHello(a);
          if (r.reply) toPc.push(r.reply);
        }
        const p = toPc.shift();
        if (p) {
          const r = pc.handleHello(p);
          if (r.reply) toAndroid.push(r.reply);
        }
      }
      expect(pc.isEstablished).toBe(true);
      expect(android.isEstablished).toBe(true);
      expect(pc.getPeerNonce()?.equals(android.localNonce)).toBe(true);
      expect(android.getPeerNonce()?.equals(pc.localNonce)).toBe(true);
      // 双方向で実際に通信できる
      expect(android.decrypt(pc.encrypt(Buffer.from('p2a'))).toString()).toBe('p2a');
      expect(pc.decrypt(android.encrypt(Buffer.from('a2p'))).toString()).toBe('a2p');
    };

    run('pc');
    run('android');
    run('both');
  });

  it('未確立ではデータを送受信できず、静的鍵では暗号化しない', () => {
    const { pc, android } = makeSessionPair(VEC_AUTH_TOKEN);
    expect(() => pc.encrypt(Buffer.from('x'))).toThrow();
    expect(() => android.decrypt(Buffer.alloc(64))).toThrow();
    handshake(pc, android);
    pc.dropSession();
    expect(pc.isEstablished).toBe(false);
    expect(() => pc.encrypt(Buffer.from('x'))).toThrow();
  });

  it('セッションごとにカウンタが 1 から振り直され、再ハンドシェイクで鍵が変わる', () => {
    const creds = deriveRelayCredentials(VEC_AUTH_TOKEN);
    const pc = new RelaySession({
      helloMacKey: creds.helloMacKey,
      baseKey: creds.baseKey,
      localRole: RELAY_ROLE_PC,
      localNonce: VEC_N_PC
    });
    const nonce2 = Buffer.alloc(32, 0x77);
    const android1 = new RelaySession({
      helloMacKey: creds.helloMacKey,
      baseKey: creds.baseKey,
      localRole: RELAY_ROLE_ANDROID,
      localNonce: VEC_N_ANDROID
    });
    const android2 = new RelaySession({
      helloMacKey: creds.helloMacKey,
      baseKey: creds.baseKey,
      localRole: RELAY_ROLE_ANDROID,
      localNonce: nonce2
    });

    handshake(pc, android1);
    const s1p1 = pc.encrypt(Buffer.from('s1-1'));
    const s1p2 = pc.encrypt(Buffer.from('s1-2'));
    expect(s1p1.readBigUInt64BE(6)).toBe(1n);
    expect(s1p2.readBigUInt64BE(6)).toBe(2n);
    const a1p1 = android1.encrypt(Buffer.from('a1'));
    expect(pc.decrypt(a1p1).toString()).toBe('a1');

    // Android が再接続（新 nonce）。PC は同じ接続のまま、返事を確かめてから鍵を張り直す
    const r = pc.handleHello(android2.createHello());
    expect(r.newSession).toBe(false);
    expect(r.reply).not.toBeNull();
    const r2 = android2.handleHello(r.reply!);
    expect(pc.handleHello(r2.reply!)).toMatchObject({ newSession: true, reply: null });
    const s2p1 = pc.encrypt(Buffer.from('s2-1'));
    expect(s2p1.readBigUInt64BE(6)).toBe(1n); // カウンタが 1 に戻る
    expect(android2.decrypt(s2p1).toString()).toBe('s2-1');
    // 同じ counter=1 でも鍵が違うので暗号文の本体が異なる
    expect(s2p1.subarray(14).equals(s1p1.subarray(14))).toBe(false);

    // 受信カウンタも新セッションで 0 に戻る（Android2 -> PC の counter=1 を再度受理できる）
    const a2p1 = android2.encrypt(Buffer.from('a2-1'));
    expect(a2p1.readBigUInt64BE(6)).toBe(1n);
    expect(pc.decrypt(a2p1).toString()).toBe('a2-1');
  });

  it('同一セッション内のリプレイ・改ざん・方向不一致・v1 パケットを拒否し、カウンタを汚染しない', () => {
    const { pc, android } = makeSessionPair(VEC_AUTH_TOKEN);
    handshake(pc, android);

    const pkt1 = pc.encrypt(Buffer.from('msg-1'));
    const pkt2 = pc.encrypt(Buffer.from('msg-2'));
    const pkt3 = pc.encrypt(Buffer.from('msg-3'));

    expect(android.decrypt(pkt1).toString()).toBe('msg-1');
    // 同一パケットの再送
    expect(() => android.decrypt(pkt1)).toThrow();
    // counter=3 を受理した後の counter=2（古い）
    expect(android.decrypt(pkt3).toString()).toBe('msg-3');
    expect(() => android.decrypt(pkt2)).toThrow();

    // 改ざん（タグ・暗号文・AAD）は拒否され、正規パケットは後から受理できる
    const pkt4 = pc.encrypt(Buffer.from('msg-4'));
    const badTag = Buffer.from(pkt4);
    badTag[badTag.length - 1] ^= 0xff;
    expect(() => android.decrypt(badTag)).toThrow();
    const badBody = Buffer.from(pkt4);
    badBody[14] ^= 0x01;
    expect(() => android.decrypt(badBody)).toThrow();
    expect(android.decrypt(pkt4).toString()).toBe('msg-4');

    // 方向不一致: 自分が送ったパケットを自分で復号 / 方向バイト書き換え
    const pkt5 = pc.encrypt(Buffer.from('wrong-dir'));
    expect(() => pc.decrypt(pkt5)).toThrow();
    const flipped = Buffer.from(pkt5);
    flipped[1] = RELAY_DIRECTION_ANDROID_TO_PC;
    expect(() => android.decrypt(flipped)).toThrow();

    // v1 パケット（版バイト 0x01）は拒否
    const pkt6 = pc.encrypt(Buffer.from('v1'));
    const asV1 = Buffer.from(pkt6);
    asV1[0] = 0x01;
    expect(() => android.decrypt(asV1)).toThrow();

    // counter=0 / nonce 先頭が非 0 は拒否
    const zeroCounter = Buffer.from(pkt6);
    zeroCounter.fill(0, 6, 14);
    expect(() => android.decrypt(zeroCounter)).toThrow();
    const badPrefix = Buffer.from(pkt6);
    badPrefix[2] = 0x01;
    expect(() => android.decrypt(badPrefix)).toThrow();

    // 長さ不足
    expect(() => android.decrypt(Buffer.alloc(10))).toThrow();

    // ここまでの失敗で汚染されていなければ、まだ未使用の pkt6 は受理できる
    expect(android.decrypt(pkt6).toString()).toBe('v1');
  });

  it('旧セッションのパケットは再ハンドシェイク後に認証失敗で捨てられる（セッション丸ごとのリプレイ防止）', () => {
    const creds = deriveRelayCredentials(VEC_AUTH_TOKEN);
    const mk = (role: RelayRole, nonceByte: number) =>
      new RelaySession({
        helloMacKey: creds.helloMacKey,
        baseKey: creds.baseKey,
        localRole: role,
        localNonce: Buffer.alloc(32, nonceByte)
      });

    const pcOld = mk(RELAY_ROLE_PC, 0x01);
    const andOld = mk(RELAY_ROLE_ANDROID, 0x02);
    handshake(pcOld, andOld);
    const recordedFromPc = pcOld.encrypt(Buffer.from('recorded-pc'));
    const recordedFromAndroid = andOld.encrypt(Buffer.from('recorded-android'));

    // PC・Android がともに再接続（新 nonce）した新セッション
    const pcNew = mk(RELAY_ROLE_PC, 0x03);
    const andNew = mk(RELAY_ROLE_ANDROID, 0x04);
    handshake(pcNew, andNew);

    // 悪意ある中継が旧セッションの録画を流し込む
    expect(() => andNew.decrypt(recordedFromPc)).toThrow();
    expect(() => pcNew.decrypt(recordedFromAndroid)).toThrow();

    // 新セッションは影響を受けず通信できる
    expect(andNew.decrypt(pcNew.encrypt(Buffer.from('fresh'))).toString()).toBe('fresh');

    // PC だけが同じ接続のまま、Android が新 nonce で再接続した場合も、旧 Android セッションの録画は通らない
    const andNew2 = mk(RELAY_ROLE_ANDROID, 0x05);
    const r = pcNew.handleHello(andNew2.createHello());
    pcNew.handleHello(andNew2.handleHello(r.reply!).reply!);
    expect(() => pcNew.decrypt(recordedFromAndroid)).toThrow();
    expect(andNew2.decrypt(pcNew.encrypt(Buffer.from('again'))).toString()).toBe('again');
  });

  it('中継が偽の切断や録画した HELLO を送っても、同じ鍵とカウンタには戻らない', () => {
    const { pc, android } = makeSessionPair(VEC_AUTH_TOKEN);
    const firstHello = android.createHello();
    handshake(pc, android);
    const confirmHello = android.createHello(); // seen = PC の nonce が入った HELLO
    const recorded = android.encrypt(Buffer.from('recorded'));
    const before = pc.encrypt(Buffer.from('same plaintext'));
    expect(pc.decrypt(recorded).toString()).toBe('recorded');

    // つながったままの再送では何も変わらない
    for (const hello of [firstHello, confirmHello]) {
      expect(pc.handleHello(hello).newSession).toBe(false);
      expect(() => pc.decrypt(recorded)).toThrow();
    }

    // 偽の「相手がオフライン」のあとに録画を送り直す
    const oldNonce = Buffer.from(pc.localNonce);
    pc.dropSession();
    expect(pc.localNonce.equals(oldNonce)).toBe(false);
    for (const hello of [firstHello, confirmHello]) {
      expect(pc.handleHello(hello).newSession).toBe(false);
      expect(pc.isEstablished).toBe(false);
      expect(() => pc.decrypt(recorded)).toThrow();
    }

    // 本物の相手とは、新しい鍵でつなぎ直せる
    exchangeHellos(pc, android);
    const after = pc.encrypt(Buffer.from('same plaintext'));
    expect(after.subarray(2, 14).equals(before.subarray(2, 14))).toBe(true);
    expect(after.subarray(14).equals(before.subarray(14))).toBe(false);
    expect(android.decrypt(after).toString()).toBe('same plaintext');
    expect(() => pc.decrypt(recorded)).toThrow();
  });

  it('同じ接続の中で、前の相手の HELLO を送り直しても前の鍵には戻らない（A→B→A）', () => {
    const { pc, android } = makeSessionPair(VEC_AUTH_TOKEN);
    const { android: android2 } = makeSessionPair(VEC_AUTH_TOKEN);
    handshake(pc, android);
    const helloA = android.createHello();
    const recorded = android.encrypt(Buffer.from('recorded'));
    handshake(pc, android2);

    expect(pc.handleHello(helloA)).toEqual({ valid: false, newSession: false, reply: null });
    expect(() => pc.decrypt(recorded)).toThrow();
    expect(android2.decrypt(pc.encrypt(Buffer.from('ok'))).toString()).toBe('ok');
  });

  it('HELLO の返事を確かめない旧版（3.5.0 まで）ともつながる', () => {
    // 旧版: 新しい相手 nonce を見た時点で鍵を作り、seen が違うときだけ返信する
    const creds = deriveRelayCredentials(VEC_AUTH_TOKEN);
    const legacy = (role: RelayRole) => {
      const nonce = Buffer.alloc(32, role + 0x41);
      let peer: Buffer | null = null;
      return {
        nonce,
        peer: () => peer,
        hello: () => buildRelayHello(creds.helloMacKey, role, nonce, peer),
        handle(packet: Buffer): Buffer | null {
          const h = parseRelayHello(
            creds.helloMacKey,
            packet,
            role === RELAY_ROLE_PC ? RELAY_ROLE_ANDROID : RELAY_ROLE_PC
          )!;
          peer = h.nonce;
          return h.seenPeerNonce.equals(nonce) ? null : buildRelayHello(creds.helloMacKey, role, nonce, peer);
        }
      };
    };
    for (const newRole of [RELAY_ROLE_PC, RELAY_ROLE_ANDROID] as RelayRole[]) {
      for (const firstNew of [true, false]) {
        const { pc, android } = makeSessionPair(VEC_AUTH_TOKEN);
        const session = newRole === RELAY_ROLE_PC ? pc : android;
        const old = legacy(newRole === RELAY_ROLE_PC ? RELAY_ROLE_ANDROID : RELAY_ROLE_PC);
        // 中継は両方に peerOnline を送るので、どちらも最初に HELLO を送る
        const toOld: Buffer[] = [session.createHello()];
        const toNew: Buffer[] = [old.hello()];
        let rounds = 0;
        while (toOld.length + toNew.length > 0) {
          expect((rounds += 1)).toBeLessThan(10);
          const steps = [
            () => {
              const p = toNew.shift();
              const r = p && session.handleHello(p).reply;
              if (r) toOld.push(r);
            },
            () => {
              const p = toOld.shift();
              const r = p && old.handle(p);
              if (r) toNew.push(r);
            }
          ];
          for (const step of firstNew ? steps : steps.reverse()) step();
        }
        expect(session.getPeerNonce()?.equals(old.nonce)).toBe(true);
        expect(old.peer()?.equals(session.localNonce)).toBe(true);
      }
    }
  });

  it('内部フレーム・チャンクの pack/unpack が動作する', () => {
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
      deviceName: 'Relay Phone',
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
    const creds = deriveRelayCredentials(authToken);
    const { roomId, authProof } = creds;
    const androidRelayWsUrl = buildRelayWsUrl(relayServer.baseUrl, roomId).replace(
      'role=pc',
      'role=android'
    );
    const androidCipher = new RelaySession({
      helloMacKey: creds.helloMacKey,
      baseKey: creds.baseKey,
      localRole: RELAY_ROLE_ANDROID
    });

    const androidWs = new WebSocket(androidRelayWsUrl, {
      headers: { Authorization: `Bearer ${authProof}` }
    });
    attachMockAndroidHandshake(androidWs, androidCipher);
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
      if (isHelloPacket(rawDataToBuffer(raw))) return;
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

    const creds = deriveRelayCredentials(authToken);
    const { roomId, authProof } = creds;
    const androidCipher = new RelaySession({
      helloMacKey: creds.helloMacKey,
      baseKey: creds.baseKey,
      localRole: RELAY_ROLE_ANDROID
    });
    const androidWs = new WebSocket(
      buildRelayWsUrl(relayServer.baseUrl, roomId).replace('role=pc', 'role=android'),
      { headers: { Authorization: `Bearer ${authProof}` } }
    );
    attachMockAndroidHandshake(androidWs, androidCipher);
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
        if (isHelloPacket(rawDataToBuffer(raw))) return;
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

  it('ハンドシェイク完了までは connected にならず送信不可で、Android 再接続後は新セッションで再開できる', async () => {
    const relayServer = await startMockRelayServer();
    cleanups.push(() => relayServer.close());

    const authToken = '0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef';
    const changes: boolean[] = [];
    const received: string[] = [];
    const tunnel = new RelayTunnelClient({
      relayUrl: relayServer.baseUrl,
      authToken,
      localPcPort: 51820,
      pcCertFingerprint: 'a'.repeat(64),
      onPeerOnlineChange: (online) => changes.push(online),
      onWsJson: (text) => received.push(text)
    });
    cleanups.push(() => tunnel.stop('idle'));
    tunnel.start();
    await waitForCondition(() => tunnel.isWsOpen());

    const creds = deriveRelayCredentials(authToken);
    const wsUrl = buildRelayWsUrl(relayServer.baseUrl, creds.roomId).replace('role=pc', 'role=android');
    const headers = { Authorization: `Bearer ${creds.authProof}` };
    const mkAndroid = () =>
      new RelaySession({
        helloMacKey: creds.helloMacKey,
        baseKey: creds.baseKey,
        localRole: RELAY_ROLE_ANDROID
      });

    // 1. HELLO に応答しない Android: 相手はオンラインでも connected にならず送れない
    const silentWs = new WebSocket(wsUrl, { headers });
    await new Promise<void>((resolve, reject) => {
      silentWs.once('open', () => resolve());
      silentWs.once('error', reject);
    });
    await waitForCondition(() => relayServer.getRoomPeers(creds.roomId).android);
    await new Promise((r) => setTimeout(r, 100));
    expect(tunnel.isPeerOnline()).toBe(true);
    expect(tunnel.isConnected()).toBe(false);
    expect(tunnel.getState()).toBe('waiting_peer');
    expect(tunnel.sendWsJson({ type: 'x' })).toBe(false);
    await expect(tunnel.sendHttpRequest({ method: 'GET', path: '/api/health' })).rejects.toThrow();
    expect(changes).toEqual([]);
    silentWs.close();
    await waitForCondition(() => !relayServer.getRoomPeers(creds.roomId).android);

    // 2. 正常な Android がハンドシェイクして通信できる
    const android1 = mkAndroid();
    const ws1 = new WebSocket(wsUrl, { headers });
    attachMockAndroidHandshake(ws1, android1);
    const got1: string[] = [];
    ws1.on('message', (raw, isBinary) => {
      const buf = rawDataToBuffer(raw);
      if (!isBinary || isHelloPacket(buf)) return;
      const frame = unpackRelayFrame(android1.decrypt(buf));
      got1.push(frame.payload.toString('utf8'));
    });
    await waitForCondition(() => tunnel.isConnected());
    expect(tunnel.getState()).toBe('connected');
    expect(changes).toEqual([true]);
    expect(tunnel.sendWsJson({ type: 'one' })).toBe(true);
    await waitForCondition(() => got1.length === 1);
    ws1.send(android1.encrypt(packRelayJsonFrame(RELAY_FRAME_TYPES.WS_JSON, { type: 'up1' })), {
      binary: true
    });
    await waitForCondition(() => received.length === 1);
    const recordedFromOldAndroid = android1.encrypt(
      packRelayJsonFrame(RELAY_FRAME_TYPES.WS_JSON, { type: 'recorded' })
    );

    // 3. Android が再接続（新 nonce）。PC はオフライン通知 -> 再ハンドシェイクで復帰する
    ws1.close();
    await waitForCondition(() => !tunnel.isConnected());
    expect(changes).toEqual([true, false]);

    const android2 = mkAndroid();
    const ws2 = new WebSocket(wsUrl, { headers });
    attachMockAndroidHandshake(ws2, android2);
    const got2: string[] = [];
    ws2.on('message', (raw, isBinary) => {
      const buf = rawDataToBuffer(raw);
      if (!isBinary || isHelloPacket(buf)) return;
      const frame = unpackRelayFrame(android2.decrypt(buf));
      got2.push(frame.payload.toString('utf8'));
    });
    cleanups.push(() => {
      if (ws2.readyState === WebSocket.OPEN) ws2.close();
    });
    await waitForCondition(() => tunnel.isConnected());
    expect(changes).toEqual([true, false, true]);
    expect(android2.localNonce.equals(android1.localNonce)).toBe(false);

    // 旧セッションの録画を中継が再生しても PC は受理しない（認証失敗で破棄）
    ws2.send(recordedFromOldAndroid, { binary: true });
    ws2.send(android2.encrypt(packRelayJsonFrame(RELAY_FRAME_TYPES.WS_JSON, { type: 'up2' })), {
      binary: true
    });
    await waitForCondition(() => received.length === 2);
    expect(received.map((t) => JSON.parse(t).type)).toEqual(['up1', 'up2']);

    expect(tunnel.sendWsJson({ type: 'two' })).toBe(true);
    await waitForCondition(() => got2.length === 1);
    expect(JSON.parse(got2[0]).type).toBe('two');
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

  it('ストリーミングインバウンド HTTP（contentLength 省略・複数チャンク）が動作し、上限超過時は HTTP_REQ_END 前に即エラーになる', async () => {
    const relayServer = await startMockRelayServer();
    cleanups.push(() => relayServer.close());

    const tempRoot = createTempDir('linkflow-relay-stream-');
    const security = new SecurityManager({
      storageDir: path.join(tempRoot, 'store'),
      pcName: 'TEST-PC-STREAM',
      safeStorageOverride: null,
      defaultSettings: {
        photosDir: path.join(tempRoot, 'photos'),
        downloadsDir: path.join(tempRoot, 'downloads')
      }
    });
    const identity = security.getOrCreateIdentity();
    const authToken = security.generateAuthToken();
    const androidCert = generateSelfSignedCert('android-stream');
    security.savePairedDevice({
      deviceId: 'android-stream-1',
      deviceName: 'Stream Phone',
      androidPort: 51821,
      androidCertFingerprint: androidCert.certFingerprint,
      lastLanIp: null,
      authToken,
      pairedAt: Date.now()
    });

    const receivedFiles: Array<{ fileName: string; size: number }> = [];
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
        onFileReceived: (info) => {
          receivedFiles.push({ fileName: info.fileName, size: info.size });
        }
      }
    });
    cleanups.push(async () => {
      await server.stop();
      fs.rmSync(tempRoot, { recursive: true, force: true });
    });
    const localPort = await server.start();

    const tunnel = new RelayTunnelClient({
      relayUrl: relayServer.baseUrl,
      authToken,
      localPcPort: localPort,
      pcCertFingerprint: identity.certFingerprint,
      maxInboundBodyBytes: 1024
    });
    cleanups.push(() => tunnel.stop('idle'));
    tunnel.start();

    const creds = deriveRelayCredentials(authToken);
    const androidRelayWsUrl = buildRelayWsUrl(relayServer.baseUrl, creds.roomId).replace(
      'role=pc',
      'role=android'
    );
    const androidCipher = new RelaySession({
      helloMacKey: creds.helloMacKey,
      baseKey: creds.baseKey,
      localRole: RELAY_ROLE_ANDROID
    });
    const androidWs = new WebSocket(androidRelayWsUrl, {
      headers: { Authorization: `Bearer ${creds.authProof}` }
    });
    attachMockAndroidHandshake(androidWs, androidCipher);
    cleanups.push(() => {
      if (androidWs.readyState === WebSocket.OPEN) androidWs.close();
    });

    await waitForCondition(() => tunnel.isConnected());

    const responses = new Map<string, { status: number; chunks: Buffer[]; done: boolean; err?: string }>();
    androidWs.on('message', (raw, isBinary) => {
      if (!isBinary) return;
      const buf = rawDataToBuffer(raw);
      if (isHelloPacket(buf)) return;
      const frame = unpackRelayFrame(androidCipher.decrypt(buf));
      if (frame.frameType === RELAY_FRAME_TYPES.HTTP_RES_START) {
        const s = JSON.parse(frame.payload.toString('utf8')) as { id: string; status: number };
        responses.set(s.id, { status: s.status, chunks: [], done: false });
      } else if (frame.frameType === RELAY_FRAME_TYPES.HTTP_RES_CHUNK) {
        const c = unpackRelayChunkPayload(frame.payload);
        responses.get(c.id)?.chunks.push(c.chunk);
      } else if (frame.frameType === RELAY_FRAME_TYPES.HTTP_RES_END) {
        const e = JSON.parse(frame.payload.toString('utf8')) as { id: string };
        const entry = responses.get(e.id);
        if (entry) entry.done = true;
      } else if (frame.frameType === RELAY_FRAME_TYPES.HTTP_ERR) {
        const err = JSON.parse(frame.payload.toString('utf8')) as { id: string; message: string };
        responses.set(err.id, { status: 0, chunks: [], done: true, err: err.message });
      }
    });

    // 1. contentLength 未指定のまま複数チャンクを送信してストリーミング受信成功
    const okId = 'stream-ok-1';
    androidWs.send(
      androidCipher.encrypt(
        packRelayJsonFrame(RELAY_FRAME_TYPES.HTTP_REQ_START, {
          id: okId,
          method: 'POST',
          path: '/api/upload',
          headers: {
            Authorization: `Bearer ${authToken}`,
            'Content-Type': 'application/octet-stream',
            'X-Transfer-Id': 'tx-stream-ok',
            'X-File-Name': encodeURIComponent('stream.bin'),
            'X-Transfer-Kind': 'file'
          }
        })
      ),
      { binary: true }
    );
    androidWs.send(
      androidCipher.encrypt(
        packRelayChunkFrame(RELAY_FRAME_TYPES.HTTP_REQ_CHUNK, okId, Buffer.alloc(300, 0x41))
      ),
      { binary: true }
    );
    androidWs.send(
      androidCipher.encrypt(
        packRelayChunkFrame(RELAY_FRAME_TYPES.HTTP_REQ_CHUNK, okId, Buffer.alloc(300, 0x42))
      ),
      { binary: true }
    );
    androidWs.send(
      androidCipher.encrypt(packRelayJsonFrame(RELAY_FRAME_TYPES.HTTP_REQ_END, { id: okId })),
      { binary: true }
    );

    await waitForCondition(() => responses.get(okId)?.done === true);
    const okEntry = responses.get(okId)!;
    expect(okEntry.status).toBe(200);
    expect(JSON.parse(Buffer.concat(okEntry.chunks).toString('utf8')).ok).toBe(true);
    expect(receivedFiles).toEqual([{ fileName: 'stream.bin', size: 600 }]);

    // 2. maxInboundBodyBytes (1024) 超過時は HTTP_REQ_END を送らなくても即 HTTP_ERR が返る
    const bigId = 'stream-over-1';
    androidWs.send(
      androidCipher.encrypt(
        packRelayJsonFrame(RELAY_FRAME_TYPES.HTTP_REQ_START, {
          id: bigId,
          method: 'POST',
          path: '/api/upload',
          headers: {
            Authorization: `Bearer ${authToken}`,
            'Content-Type': 'application/octet-stream',
            'X-File-Name': 'over.bin',
            'X-Transfer-Kind': 'file'
          }
        })
      ),
      { binary: true }
    );
    androidWs.send(
      androidCipher.encrypt(
        packRelayChunkFrame(RELAY_FRAME_TYPES.HTTP_REQ_CHUNK, bigId, Buffer.alloc(600, 0x43))
      ),
      { binary: true }
    );
    androidWs.send(
      androidCipher.encrypt(
        packRelayChunkFrame(RELAY_FRAME_TYPES.HTTP_REQ_CHUNK, bigId, Buffer.alloc(600, 0x44))
      ),
      { binary: true }
    );

    await waitForCondition(() => responses.get(bigId)?.done === true);
    expect(responses.get(bigId)?.err).toContain('上限');
  });
});
