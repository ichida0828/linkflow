import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { afterEach, describe, expect, it } from 'vitest';
import { WebSocket } from 'ws';
import type { PairedDeviceInfo } from '../electron/types';
import { SecurityManager } from '../electron/security';
import { LinkFlowServer } from '../electron/server';
import { TransferManager } from '../electron/transfer';

const cleanups: Array<() => Promise<void> | void> = [];

afterEach(async () => {
  for (const fn of cleanups.splice(0).reverse()) await fn();
});

function device(id: string, token: string): PairedDeviceInfo {
  return {
    deviceId: id,
    deviceName: id,
    androidPort: 51821,
    androidCertFingerprint: 'a'.repeat(64),
    lastLanIp: null,
    authToken: token,
    pairedAt: Date.now()
  };
}

const TOKEN_A = '1'.repeat(64);
const TOKEN_B = '2'.repeat(64);

async function setup() {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'lf-disconnect-'));
  cleanups.push(() => fs.rmSync(dir, { recursive: true, force: true }));
  const security = new SecurityManager({
    storageDir: dir,
    pcName: 'TEST-PC',
    safeStorageOverride: null,
    defaultSettings: { photosDir: dir, downloadsDir: dir }
  });
  security.savePairedDevice(device('phone-a', TOKEN_A));
  security.savePairedDevice(device('phone-b', TOKEN_B));
  const urls: string[] = [];
  const server = new LinkFlowServer({
    port: 0,
    host: '127.0.0.1',
    security,
    transfer: new TransferManager(() => security.getSettings()),
    callbacks: { onOpenUrl: (url) => void urls.push(url) }
  });
  const port = await server.start();
  cleanups.push(() => server.stop());
  const connect = (route: string, token: string) =>
    new Promise<WebSocket>((resolve, reject) => {
      const ws = new WebSocket(`wss://127.0.0.1:${port}${route}`, {
        rejectUnauthorized: false,
        headers: { Authorization: `Bearer ${token}` }
      });
      cleanups.push(() => ws.terminate());
      ws.on('open', () => resolve(ws));
      ws.on('error', reject);
    });
  return { security, server, connect, urls };
}

const closed = (ws: WebSocket) =>
  new Promise<void>((resolve) => {
    if (ws.readyState === WebSocket.CLOSED) resolve();
    else ws.once('close', () => resolve());
  });

async function pingPong(ws: WebSocket): Promise<void> {
  await new Promise<void>((resolve) => {
    ws.once('message', () => resolve());
    ws.send(JSON.stringify({ type: 'ping', ts: 1 }));
  });
}

describe('端末の解除で、開いている接続も切る', () => {
  it('解除した端末の WebSocket を画面用も含めて閉じ、ほかの端末は残す', async () => {
    const { security, server, connect } = await setup();
    const a = await Promise.all(
      ['/ws', '/ws/pc-screen', '/ws/phone-screen'].map((route) => connect(route, TOKEN_A))
    );
    const b = await connect('/ws', TOKEN_B);
    const bScreen = await connect('/ws/pc-screen', TOKEN_B);

    security.removePairedDevice('phone-a');
    server.disconnectDevice('phone-a');

    await Promise.all(a.map(closed));
    await pingPong(b);
    expect(b.readyState).toBe(WebSocket.OPEN);
    expect(bScreen.readyState).toBe(WebSocket.OPEN);
    await expect(connect('/ws', TOKEN_A)).rejects.toThrow();
  });

  it('接続が残っていても、解除済みの端末からの操作は受け付けない', async () => {
    const { security, connect, urls } = await setup();
    const a = await connect('/ws', TOKEN_A);
    const b = await connect('/ws', TOKEN_B);
    security.removePairedDevice('phone-a');

    a.send(JSON.stringify({ type: 'open_url', url: 'https://example.com/a' }));
    b.send(JSON.stringify({ type: 'open_url', url: 'https://example.com/b' }));
    await pingPong(b);
    // a は返事が来ないので、少し待ってから確かめる
    await new Promise((r) => setTimeout(r, 200));
    expect(urls).toEqual(['https://example.com/b']);
  });
});
