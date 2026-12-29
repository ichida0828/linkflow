import crypto from 'node:crypto';
import fs from 'node:fs';
import https from 'node:https';
import os from 'node:os';
import path from 'node:path';
import tls from 'node:tls';
import { afterEach, describe, expect, it } from 'vitest';
import { WebSocket } from 'ws';
import { AndroidHttpsClient, CertificatePinningError } from '../electron/client';
import { PAIR_TOKEN_TTL_MS } from '../electron/protocol';
import {
  computeCertFingerprintFromDer,
  generateSelfSignedCert,
  SecurityManager
} from '../electron/security';
import { LinkFlowServer } from '../electron/server';
import { TransferManager } from '../electron/transfer';

function createTempDir(prefix: string): string {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

function pinnedHttpsRequest(
  port: number,
  expectedFingerprint: string,
  method: 'GET' | 'POST',
  reqPath: string,
  headers: Record<string, string>,
  body?: Buffer
): Promise<{ statusCode: number; body: string }> {
  return new Promise((resolve, reject) => {
    const req = https.request(
      {
        host: '127.0.0.1',
        port,
        method,
        path: reqPath,
        headers,
        rejectUnauthorized: false
      },
      (res) => {
        const chunks: Buffer[] = [];
        res.on('data', (c: Buffer) => chunks.push(c));
        res.on('end', () => {
          resolve({
            statusCode: res.statusCode ?? 0,
            body: Buffer.concat(chunks).toString('utf8')
          });
        });
      }
    );

    req.on('socket', (sock: tls.TLSSocket) => {
      sock.once('secureConnect', () => {
        const fp = computeCertFingerprintFromDer(Buffer.from(sock.getPeerCertificate(true).raw));
        if (fp !== expectedFingerprint) {
          req.destroy(new Error('テスト側ピンニング検証エラー'));
        }
      });
    });

    req.on('error', reject);
    if (body) req.write(body);
    req.end();
  });
}

describe('server & client: ペアリング・認証・証明書ピンニング・アップロード統合テスト', () => {
  const cleanups: Array<() => Promise<void> | void> = [];

  afterEach(async () => {
    while (cleanups.length > 0) {
      const fn = cleanups.pop()!;
      await fn();
    }
  });

  function setupPcEnvironment() {
    const tempRoot = createTempDir('linkflow-test-');
    const storageDir = path.join(tempRoot, 'store');
    const photosDir = path.join(tempRoot, 'Pictures', 'LinkFlow');
    const downloadsDir = path.join(tempRoot, 'Downloads', 'LinkFlow');

    const security = new SecurityManager({
      storageDir,
      pcName: 'TEST-PC',
      safeStorageOverride: null,
      defaultSettings: {
        photosDir,
        downloadsDir,
        autoCopyReceivedImages: true
      }
    });

    const copiedPaths: string[] = [];
    const notifications: Array<{ title: string; body: string; path: string }> = [];
    const openedUrls: string[] = [];

    const transfer = new TransferManager(() => security.getSettings(), {
      copyImageToClipboard: (filePath) => {
        copiedPaths.push(filePath);
        return true;
      },
      showNotification: (title, body, onClickPath) => {
        notifications.push({ title, body, path: onClickPath });
      }
    });

    const server = new LinkFlowServer({
      port: 0,
      host: '127.0.0.1',
      security,
      transfer,
      callbacks: {
        onOpenUrl: (url) => {
          openedUrls.push(url);
        }
      }
    });

    cleanups.push(async () => {
      await server.stop();
      fs.rmSync(tempRoot, { recursive: true, force: true });
    });

    return {
      tempRoot,
      photosDir,
      downloadsDir,
      security,
      server,
      copiedPaths,
      notifications,
      openedUrls
    };
  }

  it('ペアリングが成功し、pairToken の再利用や期限切れを 401 で拒否する', async () => {
    const { security, server } = setupPcEnvironment();
    const port = await server.start();
    const identity = security.getOrCreateIdentity();

    // /api/health は無認証で応答する
    const healthRes = await pinnedHttpsRequest(port, identity.certFingerprint, 'GET', '/api/health', {});
    expect(healthRes.statusCode).toBe(200);
    expect(JSON.parse(healthRes.body)).toEqual({
      service: 'linkflow',
      role: 'pc',
      deviceId: identity.pcId,
      deviceName: 'TEST-PC',
      protocolVersion: 1
    });

    // 期限切れトークンの検証（単体）
    const expiredIssued = security.issuePairToken(1000);
    expect(security.consumePairToken(expiredIssued.token, 1000 + PAIR_TOKEN_TTL_MS + 1)).toBe(false);

    // 正常ペアリング
    const issued = security.issuePairToken();
    const androidCert = generateSelfSignedCert('android-1');
    const pairBody = Buffer.from(
      JSON.stringify({
        pairToken: issued.token,
        deviceId: 'android-uuid-1',
        deviceName: 'Test Phone',
        androidPort: 51821,
        androidCertFingerprint: androidCert.certFingerprint
      }),
      'utf8'
    );

    const pairRes = await pinnedHttpsRequest(
      port,
      identity.certFingerprint,
      'POST',
      '/api/pair',
      { 'Content-Type': 'application/json', 'Content-Length': String(pairBody.length) },
      pairBody
    );
    expect(pairRes.statusCode).toBe(200);
    const pairJson = JSON.parse(pairRes.body) as {
      authToken: string;
      pcId: string;
      pcName: string;
    };
    expect(pairJson.authToken).toMatch(/^[0-9a-f]{64}$/);
    expect(pairJson.pcId).toBe(identity.pcId);
    expect(pairJson.pcName).toBe('TEST-PC');

    // 1回限りのため同じ pairToken は 401 で拒否される
    const replayRes = await pinnedHttpsRequest(
      port,
      identity.certFingerprint,
      'POST',
      '/api/pair',
      { 'Content-Type': 'application/json', 'Content-Length': String(pairBody.length) },
      pairBody
    );
    expect(replayRes.statusCode).toBe(401);
    expect(JSON.parse(replayRes.body)).toEqual({ error: 'unauthorized' });
  });

  it('pairKey 付きのペアリングには署名付きで返し、壊れた pairKey では pairToken を使わない', async () => {
    const { security, server } = setupPcEnvironment();
    const port = await server.start();
    const identity = security.getOrCreateIdentity();
    const { publicKey } = crypto.generateKeyPairSync('ec', { namedCurve: 'prime256v1' });
    const { token } = security.issuePairToken();
    const post = (pairKey: string) => {
      const body = Buffer.from(
        JSON.stringify({
          pairToken: token,
          deviceId: 'android-proof',
          deviceName: 'Phone',
          androidPort: 51821,
          androidCertFingerprint: identity.certFingerprint,
          pairKey
        })
      );
      return pinnedHttpsRequest(
        port,
        identity.certFingerprint,
        'POST',
        '/api/pair',
        { 'Content-Type': 'application/json', 'Content-Length': String(body.length) },
        body
      );
    };
    expect((await post('broken')).statusCode).toBe(400);
    const res = await post(publicKey.export({ format: 'der', type: 'spki' }).toString('base64'));
    expect(res.statusCode).toBe(200);
    expect(Object.keys(JSON.parse(res.body) as object)).toEqual(['proof']);
    const saved = security.getPairedDeviceById('android-proof');
    expect(saved).not.toBeNull();
    expect(res.body).not.toContain(saved!.authToken);
  });

  it('不正トークンや未認証リクエストを HTTP 401・WS 401 で拒否し、正規トークンのみ許可する', async () => {
    const { security, server, openedUrls } = setupPcEnvironment();
    const port = await server.start();
    const identity = security.getOrCreateIdentity();

    const issued = security.issuePairToken();
    const androidCert = generateSelfSignedCert('android-2');
    const pairBody = Buffer.from(
      JSON.stringify({
        pairToken: issued.token,
        deviceId: 'android-uuid-2',
        deviceName: 'Test Phone',
        androidPort: 51821,
        androidCertFingerprint: androidCert.certFingerprint
      })
    );
    const pairRes = await pinnedHttpsRequest(
      port,
      identity.certFingerprint,
      'POST',
      '/api/pair',
      { 'Content-Type': 'application/json', 'Content-Length': String(pairBody.length) },
      pairBody
    );
    const { authToken } = JSON.parse(pairRes.body) as { authToken: string };

    // HTTP トークン欠落
    const noAuthRes = await pinnedHttpsRequest(
      port,
      identity.certFingerprint,
      'POST',
      '/api/open-url',
      { 'Content-Type': 'application/json' },
      Buffer.from(JSON.stringify({ url: 'https://example.com' }))
    );
    expect(noAuthRes.statusCode).toBe(401);
    expect(JSON.parse(noAuthRes.body)).toEqual({ error: 'unauthorized' });

    // HTTP 不正トークン
    const badToken = 'f'.repeat(64);
    const badAuthRes = await pinnedHttpsRequest(
      port,
      identity.certFingerprint,
      'POST',
      '/api/open-url',
      {
        Authorization: `Bearer ${badToken}`,
        'Content-Type': 'application/json'
      },
      Buffer.from(JSON.stringify({ url: 'https://example.com' }))
    );
    expect(badAuthRes.statusCode).toBe(401);
    expect(JSON.parse(badAuthRes.body)).toEqual({ error: 'unauthorized' });

    // 危険な URL スキームは 400 Bad Request
    const badUrlRes = await pinnedHttpsRequest(
      port,
      identity.certFingerprint,
      'POST',
      '/api/open-url',
      {
        Authorization: `Bearer ${authToken}`,
        'Content-Type': 'application/json'
      },
      Buffer.from(JSON.stringify({ url: 'javascript:alert(1)' }))
    );
    expect(badUrlRes.statusCode).toBe(400);

    // 正規トークン + 有効 URL は 200 OK
    const okUrlRes = await pinnedHttpsRequest(
      port,
      identity.certFingerprint,
      'POST',
      '/api/open-url',
      {
        Authorization: `Bearer ${authToken}`,
        'Content-Type': 'application/json'
      },
      Buffer.from(JSON.stringify({ url: 'https://example.com/hello' }))
    );
    expect(okUrlRes.statusCode).toBe(200);
    expect(openedUrls).toEqual(['https://example.com/hello']);

    // WS 不正トークンは 401 拒否
    await expect(
      new Promise<void>((resolve, reject) => {
        const ws = new WebSocket(`wss://127.0.0.1:${port}/ws`, {
          rejectUnauthorized: false,
          headers: { Authorization: `Bearer ${badToken}` }
        });
        ws.on('open', () => reject(new Error('不正トークンで接続されてしまいました')));
        ws.on('unexpected-response', (_req, res) => {
          expect(res.statusCode).toBe(401);
          resolve();
        });
        ws.on('error', () => {
          // unexpected-response の後に error が出る場合がある
        });
      })
    ).resolves.toBeUndefined();

    // WS 正規トークンで接続＆ping/pong 疎通
    await new Promise<void>((resolve, reject) => {
      const ws = new WebSocket(`wss://127.0.0.1:${port}/ws`, {
        rejectUnauthorized: false,
        headers: { Authorization: `Bearer ${authToken}` }
      });
      ws.on('error', reject);
      ws.on('open', () => {
        ws.send(JSON.stringify({ type: 'ping', ts: 123456789 }));
      });
      ws.on('message', (data) => {
        const msg = JSON.parse(data.toString('utf8')) as { type: string; ts?: number };
        if (msg.type === 'pong' && msg.ts === 123456789) {
          ws.close();
          resolve();
        }
      });
    });
  });

  it('写真アップロードを受信して YYYYMMDD_HHmmss_<safeName> で保存し自動コピー・通知する', async () => {
    const { security, server, photosDir, copiedPaths, notifications } = setupPcEnvironment();
    const port = await server.start();
    const identity = security.getOrCreateIdentity();

    const issued = security.issuePairToken();
    const androidCert = generateSelfSignedCert('android-photo');
    const pairBody = Buffer.from(
      JSON.stringify({
        pairToken: issued.token,
        deviceId: 'android-photo',
        deviceName: 'Test Phone',
        androidPort: 51821,
        androidCertFingerprint: androidCert.certFingerprint
      })
    );
    const pairRes = await pinnedHttpsRequest(
      port,
      identity.certFingerprint,
      'POST',
      '/api/pair',
      { 'Content-Type': 'application/json', 'Content-Length': String(pairBody.length) },
      pairBody
    );
    const { authToken } = JSON.parse(pairRes.body) as { authToken: string };

    const imageBytes = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);
    const uploadRes = await pinnedHttpsRequest(
      port,
      identity.certFingerprint,
      'POST',
      '/api/upload',
      {
        Authorization: `Bearer ${authToken}`,
        'Content-Type': 'application/octet-stream',
        'X-Transfer-Id': 'tx-photo-1',
        'X-File-Name': encodeURIComponent('../../evil/夕焼け 写真.png'),
        'X-Mime-Type': 'image/png',
        'X-Transfer-Kind': 'photo',
        'X-File-Size': String(imageBytes.length),
        'Content-Length': String(imageBytes.length)
      },
      imageBytes
    );

    expect(uploadRes.statusCode).toBe(200);
    const uploadJson = JSON.parse(uploadRes.body) as {
      ok: boolean;
      transferId: string;
      savedPath: string;
    };
    expect(uploadJson.ok).toBe(true);
    expect(uploadJson.transferId).toBe('tx-photo-1');
    expect(path.dirname(uploadJson.savedPath)).toBe(path.resolve(photosDir));
    expect(path.basename(uploadJson.savedPath)).toMatch(/^\d{8}_\d{6}_夕焼け 写真\.png$/);
    expect(fs.readFileSync(uploadJson.savedPath)).toEqual(imageBytes);
    expect(copiedPaths).toEqual([uploadJson.savedPath]);
    expect(notifications.length).toBe(1);
    expect(notifications[0].path).toBe(uploadJson.savedPath);
  });

  it('AndroidHttpsClient は証明書フィンガープリント不一致を拒否し、一致時のみ通信する', async () => {
    const serverCert = generateSelfSignedCert('android-real');
    const authToken = '12'.repeat(32);
    const receivedAuthHeaders: Array<string | undefined> = [];

    const mockAndroidServer = https.createServer(
      { cert: serverCert.certPem, key: serverCert.keyPem },
      (req, res) => {
        receivedAuthHeaders.push(req.headers.authorization);
        if (req.url === '/api/health') {
          res.writeHead(200, { 'Content-Type': 'application/json' });
          res.end(
            JSON.stringify({
              service: 'linkflow',
              role: 'android',
              deviceId: 'android-1',
              deviceName: 'Test Phone',
              protocolVersion: 1
            })
          );
          return;
        }
        if (req.url === '/api/knock') {
          res.writeHead(200, { 'Content-Type': 'application/json' });
          res.end(JSON.stringify({ ok: true, androidPort: 51821 }));
          return;
        }
        if (req.url?.startsWith('/api/photos/recent')) {
          res.writeHead(200, { 'Content-Type': 'application/json' });
          res.end(
            JSON.stringify({
              isMetered: true,
              items: [
                {
                  id: '9001',
                  name: 'DSC_0001.jpg',
                  mimeType: 'image/jpeg',
                  size: 12345,
                  takenAt: 1733000000000,
                  width: 4000,
                  height: 3000
                }
              ]
            })
          );
          return;
        }
        if (req.url === '/api/photos/9001/thumb') {
          res.writeHead(200, { 'Content-Type': 'image/jpeg' });
          res.end(Buffer.from([0xff, 0xd8, 0xff]));
          return;
        }
        res.writeHead(404);
        res.end();
      }
    );

    await new Promise<void>((resolve) => {
      mockAndroidServer.listen(0, '127.0.0.1', resolve);
    });
    cleanups.push(
      () =>
        new Promise<void>((resolve) => {
          mockAndroidServer.close(() => resolve());
        })
    );

    const port = (mockAndroidServer.address() as { port: number }).port;

    // 1. 不正なフィンガープリントは拒否され、Bearer トークンが送信されない
    const wrongFp =
      (serverCert.certFingerprint[0] === '0' ? '1' : '0') + serverCert.certFingerprint.slice(1);
    const untrustedClient = new AndroidHttpsClient({
      expectedCertFingerprint: wrongFp,
      authToken
    });

    await expect(untrustedClient.knock('127.0.0.1', port, ['192.168.1.10'], 51820)).rejects.toBeInstanceOf(
      CertificatePinningError
    );
    expect(receivedAuthHeaders.length).toBe(0);

    // 2. 正しいフィンガープリントなら全 API が成功する
    const trustedClient = new AndroidHttpsClient({
      expectedCertFingerprint: serverCert.certFingerprint,
      authToken
    });

    const health = await trustedClient.health('127.0.0.1', port);
    expect(health.role).toBe('android');

    const knock = await trustedClient.knock('127.0.0.1', port, ['192.168.1.10'], 51820);
    expect(knock.ok).toBe(true);
    expect(knock.androidPort).toBe(51821);

    const recent = await trustedClient.fetchRecentPhotos('127.0.0.1', port, 24);
    expect(recent.isMetered).toBe(true);
    expect(recent.items[0].id).toBe('9001');

    const thumb = await trustedClient.fetchPhotoThumb('127.0.0.1', port, '9001');
    expect(thumb.contentType).toBe('image/jpeg');
    expect(thumb.buffer).toEqual(Buffer.from([0xff, 0xd8, 0xff]));
  });
});
