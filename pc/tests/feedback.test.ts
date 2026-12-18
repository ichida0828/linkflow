import { describe, expect, it, vi } from 'vitest';
import {
  buildFeedbackPayload,
  buildFeedbackUrl,
  collectDeviceInfo,
  describeFeedbackFailure,
  describeOs,
  describeTransportForFeedback,
  sendFeedback,
  type FeedbackPreview
} from '../electron/feedback';
import { formatDeviceInfoLine, formatTransportLabel } from '../src/settings/FeedbackDetail';

const preview: FeedbackPreview = {
  deviceInfo: { appVersion: '2.1.0', edition: 'git', os: 'Windows 10.0.26300', device: 'x64' },
  transport: 'relay'
};

describe('ご意見: 送る JSON の組み立て', () => {
  it('両方のフラグが ON なら端末情報と接続の状態を入れる', () => {
    expect(
      buildFeedbackPayload(
        { message: ' こんにちは ', contact: ' a@example.com ', includeDeviceInfo: true, includeConnection: true },
        preview
      )
    ).toEqual({
      platform: 'pc',
      message: 'こんにちは',
      contact: 'a@example.com',
      appVersion: '2.1.0',
      edition: 'git',
      device: 'x64',
      os: 'Windows 10.0.26300',
      transport: 'relay'
    });
  });

  it('外したフラグの情報と、空の連絡先は入れない', () => {
    const payload = buildFeedbackPayload(
      { message: 'a', contact: '  ', includeDeviceInfo: false, includeConnection: false },
      preview
    );
    expect(payload).toEqual({ platform: 'pc', message: 'a' });
    const onlyConn = buildFeedbackPayload(
      { message: 'a', includeDeviceInfo: false, includeConnection: true },
      preview
    );
    expect(onlyConn).toEqual({ platform: 'pc', message: 'a', transport: 'relay' });
  });
});

describe('ご意見: 端末情報・接続の状態', () => {
  it('接続経路を文字列にする（未接続は none）', () => {
    expect(describeTransportForFeedback(true, 'relay')).toBe('relay');
    expect(describeTransportForFeedback(true, 'p2p')).toBe('p2p');
    expect(describeTransportForFeedback(false, 'lan')).toBe('none');
    expect(describeTransportForFeedback(true, null)).toBe('none');
  });

  it('OS の表記にホスト名などを含めない', () => {
    expect(describeOs('win32', '10.0.26300')).toBe('Windows 10.0.26300');
    const info = collectDeviceInfo('2.1.0', 'store');
    expect(Object.keys(info).sort()).toEqual(['appVersion', 'device', 'edition', 'os']);
    expect(info.edition).toBe('store');
  });

  it('画面に出す表示文字列', () => {
    expect(formatDeviceInfoLine(preview)).toBe('LinkFlow 2.1.0（Git 版）・Windows 10.0.26300・x64');
    expect(formatTransportLabel('relay')).toBe('クラウド中継');
    expect(formatTransportLabel('none')).toBe('未接続');
  });
});

describe('ご意見: 状態コードの案内と送信先', () => {
  it('状態コードを日本語の案内にする', () => {
    expect(describeFeedbackFailure(429)).toContain('送る回数が多すぎます');
    expect(describeFeedbackFailure(400)).toContain('本文が長すぎないか');
    expect(describeFeedbackFailure(413)).toContain('本文が長すぎないか');
    expect(describeFeedbackFailure(null)).toContain('インターネットにつながっているか');
    expect(describeFeedbackFailure(500)).toContain('時間をおいてもう一度');
  });

  it('末尾の / を除いて /feedback をつなぐ', () => {
    expect(buildFeedbackUrl('https://x.example/')).toBe('https://x.example/feedback');
    expect(buildFeedbackUrl(' https://x.example ')).toBe('https://x.example/feedback');
  });
});

describe('ご意見: 送信', () => {
  const req = { message: 'テスト', includeDeviceInfo: true, includeConnection: true };

  it('成功（200）', async () => {
    const f = vi.fn().mockResolvedValue({ status: 200, ok: true });
    const r = await sendFeedback('https://x.example/', req, preview, f);
    expect(r).toEqual({ ok: true });
    const [url, init] = f.mock.calls[0];
    expect(url).toBe('https://x.example/feedback');
    expect(init.method).toBe('POST');
    expect(init.headers['Content-Type']).toBe('application/json');
    expect(JSON.parse(init.body).message).toBe('テスト');
  });

  it('429 は送りすぎの案内', async () => {
    const f = vi.fn().mockResolvedValue({ status: 429, ok: false });
    const r = await sendFeedback('https://x.example', req, preview, f);
    expect(r).toMatchObject({ ok: false, kind: 'http', status: 429 });
    expect(r.ok === false && r.message).toContain('送る回数が多すぎます');
  });

  it('通信失敗は通信の案内', async () => {
    const f = vi.fn().mockRejectedValue(new Error('network'));
    const r = await sendFeedback('https://x.example', req, preview, f);
    expect(r).toMatchObject({ ok: false, kind: 'network' });
  });

  it('空の本文・長すぎる本文は送らない', async () => {
    const f = vi.fn();
    expect(await sendFeedback('https://x', { ...req, message: '   ' }, preview, f)).toMatchObject({ ok: false });
    expect(await sendFeedback('https://x', { ...req, message: 'a'.repeat(4001) }, preview, f)).toMatchObject({
      ok: false
    });
    expect(f).not.toHaveBeenCalled();
  });

  it('タイムアウトで中断すると通信失敗になる', async () => {
    const f = vi.fn(
      (_u: string, init: RequestInit) =>
        new Promise<{ status: number; ok: boolean }>((_res, rej) => {
          init.signal?.addEventListener('abort', () => rej(new Error('abort')));
        })
    );
    const r = await sendFeedback('https://x', req, preview, f, 20);
    expect(r).toMatchObject({ ok: false, kind: 'network' });
  });
});
