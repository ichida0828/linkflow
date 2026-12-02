import { describe, expect, it } from 'vitest';
import { ClipboardSyncManager, type ClipboardAdapter } from '../electron/clipboardSync';
import {
  PhoneClipboardWatcher,
  type PhoneClipboardSessionLike
} from '../electron/phoneClipboardWatcher';
import { ScrcpyDeviceMessageParser, type ScrcpyUhidSessionOptions } from '../electron/scrcpyUhidClient';
import { createDefaultAppSettings } from '../electron/security';

function clipboardMessage(text: string): Buffer {
  const body = Buffer.from(text, 'utf8');
  const head = Buffer.alloc(5);
  head[0] = 0;
  head.writeUInt32BE(body.length, 1);
  return Buffer.concat([head, body]);
}

describe('ScrcpyDeviceMessageParser（scrcpy-server からのメッセージ）', () => {
  it('クリップボードの文字を取り出し、分割して届いても組み立て直す', () => {
    const got: string[] = [];
    const parser = new ScrcpyDeviceMessageParser((t) => got.push(t));
    const msg = clipboardMessage('スマホでコピーした文字');
    // UTF-8 の途中で切れても化けないこと
    parser.push(msg.subarray(0, 3));
    parser.push(msg.subarray(3, 9));
    expect(got).toEqual([]);
    parser.push(msg.subarray(9));
    expect(got).toEqual(['スマホでコピーした文字']);
  });

  it('ACK と UHID 出力は読み飛ばし、続くクリップボードを拾う', () => {
    const got: string[] = [];
    const parser = new ScrcpyDeviceMessageParser((t) => got.push(t));
    const ack = Buffer.alloc(9);
    ack[0] = 1;
    const uhid = Buffer.from([2, 0, 2, 0, 1, 0x05]);
    parser.push(Buffer.concat([ack, uhid, clipboardMessage('a'), clipboardMessage('b')]));
    expect(got).toEqual(['a', 'b']);
  });

  it('空の文字は渡さない', () => {
    const got: string[] = [];
    const parser = new ScrcpyDeviceMessageParser((t) => got.push(t));
    parser.push(clipboardMessage(''));
    expect(got).toEqual([]);
  });
});

describe('ClipboardSyncManager.applyPhoneClipboardText', () => {
  function setup() {
    let current = '';
    const adapter: ClipboardAdapter = {
      readText: () => current,
      writeText: (t) => {
        current = t;
      },
      readImagePng: () => null,
      writeImagePng: () => undefined
    };
    const sent: string[] = [];
    const settings = { ...createDefaultAppSettings(), clipboardSyncEnabled: true };
    const manager = new ClipboardSyncManager(
      {
        getSettings: () => settings,
        isMetered: () => false,
        sendTextToAndroid: async (text) => {
          sent.push(text);
          return true;
        },
        sendImageToAndroid: async () => true
      },
      { adapter, now: () => 0 }
    );
    manager.captureBaseline();
    return {
      manager,
      sent,
      settings,
      setText: (t: string) => {
        current = t;
      },
      getText: () => current
    };
  }

  it('スマホのコピーを PC に入れ、スマホへ送り返さない', async () => {
    const s = setup();
    const res = s.manager.applyPhoneClipboardText('スマホから');
    expect(res.applied).toBe(true);
    expect(s.getText()).toBe('スマホから');
    await s.manager.pollOnce();
    expect(s.sent).toEqual([]);
    expect(s.manager.getHistory()[0].origin).toBe('android');
  });

  it('PC から送った文字がスマホに入って戻ってきても、書き直さず履歴も増やさない', async () => {
    const s = setup();
    s.setText('PC でコピー');
    await s.manager.pollOnce();
    expect(s.sent).toEqual(['PC でコピー']);
    const before = s.manager.getHistory().length;
    const res = s.manager.applyPhoneClipboardText('PC でコピー');
    expect(res.applied).toBe(false);
    expect(s.manager.getHistory().length).toBe(before);
  });

  it('同じ文字をスマホのアプリが後から送ってきても履歴が二重にならない', () => {
    const s = setup();
    s.manager.applyPhoneClipboardText('同じ文字');
    const res = s.manager.applyRemoteText('同じ文字', undefined, 'android');
    expect(res.applied).toBe(false);
    expect(s.manager.getHistory().length).toBe(1);
  });

  it('ユニバーサルクリップボードが OFF なら入れない', () => {
    const s = setup();
    s.settings.clipboardSyncEnabled = false;
    expect(s.manager.applyPhoneClipboardText('x').applied).toBe(false);
    expect(s.getText()).toBe('');
  });
});

describe('PhoneClipboardWatcher', () => {
  class FakeSession implements PhoneClipboardSessionLike {
    connected = false;
    constructor(public readonly opts: ScrcpyUhidSessionOptions, private readonly fail = false) {}
    async connect(): Promise<unknown> {
      if (this.fail) throw new Error('no device');
      this.connected = true;
      return {};
    }
    async disconnect(): Promise<void> {
      this.connected = false;
    }
    isConnected(): boolean {
      return this.connected;
    }
  }

  const target = { serial: '192.168.1.24:5555', adbCommand: 'adb', scrcpyServerPath: 'server' };

  it('ADB 端末があればクリップボード監視専用で接続し、コピーを渡す', async () => {
    const sessions: FakeSession[] = [];
    const texts: string[] = [];
    const watcher = new PhoneClipboardWatcher({
      isEnabled: () => true,
      resolveTarget: async () => target,
      onText: (t) => texts.push(t),
      checkIntervalMs: 60_000,
      createSession: (opts) => {
        const s = new FakeSession(opts);
        sessions.push(s);
        return s;
      }
    });
    watcher.start();
    await watcher.check();
    await new Promise((r) => setTimeout(r, 0));
    expect(sessions).toHaveLength(1);
    expect(sessions[0].opts.createUhidDevices).toBe(false);
    expect(sessions[0].opts.powerOn).toBe(false);
    expect(watcher.isActive()).toBe(true);
    sessions[0].opts.onDeviceClipboard?.('コピー');
    expect(texts).toEqual(['コピー']);
    // つながっている間は作り直さない
    await watcher.check();
    expect(sessions).toHaveLength(1);
    await watcher.stop();
    expect(watcher.isActive()).toBe(false);
    expect(sessions[0].connected).toBe(false);
  });

  it('切れたら次の確認でつなぎ直し、端末がなければ何もしない', async () => {
    const sessions: FakeSession[] = [];
    let hasDevice = false;
    const watcher = new PhoneClipboardWatcher({
      isEnabled: () => true,
      resolveTarget: async () => (hasDevice ? target : null),
      onText: () => undefined,
      checkIntervalMs: 60_000,
      createSession: (opts) => {
        const s = new FakeSession(opts);
        sessions.push(s);
        return s;
      }
    });
    watcher.start();
    await new Promise((r) => setTimeout(r, 0));
    expect(sessions).toHaveLength(0);

    hasDevice = true;
    await watcher.check();
    expect(watcher.isActive()).toBe(true);

    sessions[0].connected = false;
    sessions[0].opts.onDisconnected?.('closed');
    expect(watcher.isActive()).toBe(false);
    await watcher.check();
    expect(sessions).toHaveLength(2);
    expect(watcher.isActive()).toBe(true);
    await watcher.stop();
  });

  it('OFF にしたら監視をやめ、接続に失敗しても落ちない', async () => {
    let enabled = true;
    let fail = true;
    const sessions: FakeSession[] = [];
    const watcher = new PhoneClipboardWatcher({
      isEnabled: () => enabled,
      resolveTarget: async () => target,
      onText: () => undefined,
      checkIntervalMs: 60_000,
      createSession: (opts) => {
        const s = new FakeSession(opts, fail);
        sessions.push(s);
        return s;
      }
    });
    watcher.start();
    await new Promise((r) => setTimeout(r, 0));
    expect(watcher.isActive()).toBe(false);

    fail = false;
    await watcher.check();
    expect(watcher.isActive()).toBe(true);

    enabled = false;
    await watcher.check();
    expect(watcher.isActive()).toBe(false);
    expect(sessions[sessions.length - 1].connected).toBe(false);
    await watcher.stop();
  });
});
