import { describe, expect, it } from 'vitest';
import worker, { type RelayEnv } from '../src/index';
import {
  deleteExpiredFeedback,
  FEEDBACK_RETENTION_MS,
  handleFeedback,
  MAX_FEEDBACK_CONTACT_LENGTH,
  MAX_FEEDBACK_MESSAGE_LENGTH,
  parseFeedback,
  type FeedbackEnv,
} from '../src/feedback';

/** INSERT の引数を記録するだけの D1 モック */
class FakeD1 {
  readonly inserts: unknown[][] = [];
  fail = false;
  prepare(sql: string) {
    const self = this;
    return {
      bind(...args: unknown[]) {
        return {
          async run() {
            if (self.fail) throw new Error('db down');
            expect(sql).toContain('INSERT INTO feedback');
            self.inserts.push(args);
            return { meta: { changes: 1 } };
          },
        };
      },
    };
  }
}

function post(body: unknown, headers: Record<string, string> = {}): Request {
  return new Request('https://relay.example/feedback', {
    method: 'POST',
    headers: { 'content-type': 'application/json', 'cf-connecting-ip': '203.0.113.5', ...headers },
    body: typeof body === 'string' ? body : JSON.stringify(body),
  });
}

function env(db = new FakeD1(), limiter?: FeedbackEnv['FEEDBACK_LIMITER']): FeedbackEnv & { db: FakeD1 } {
  return { CODES_DB: db as unknown as D1Database, FEEDBACK_LIMITER: limiter, db };
}

describe('parseFeedback', () => {
  it('本文と送信元の種類が必須', () => {
    expect(parseFeedback({ platform: 'android' })).toEqual({ ok: false, error: 'message required' });
    expect(parseFeedback({ platform: 'ios', message: 'x' })).toEqual({ ok: false, error: 'invalid platform' });
    expect(parseFeedback({ platform: 'pc', message: '   ' })).toEqual({ ok: false, error: 'message required' });
    expect(parseFeedback(null)).toEqual({ ok: false, error: 'invalid body' });
    expect(parseFeedback([1])).toEqual({ ok: false, error: 'invalid body' });
  });

  it('長すぎる本文は受けない', () => {
    const r = parseFeedback({ platform: 'pc', message: 'あ'.repeat(MAX_FEEDBACK_MESSAGE_LENGTH + 1) });
    expect(r).toEqual({ ok: false, error: 'message too long' });
  });

  it('任意の項目は空なら null、長ければ切り詰め、制御文字は消す', () => {
    const r = parseFeedback({
      platform: 'android',
      message: ' 落ちます\u0007 ',
      contact: 'x'.repeat(MAX_FEEDBACK_CONTACT_LENGTH + 10),
      appVersion: '2.1.0',
      edition: '',
      device: 123,
      transport: 'relay',
    });
    expect(r.ok).toBe(true);
    if (!r.ok) return;
    expect(r.record.message).toBe('落ちます');
    expect(r.record.contact).toHaveLength(MAX_FEEDBACK_CONTACT_LENGTH);
    expect(r.record.appVersion).toBe('2.1.0');
    expect(r.record.edition).toBeNull();
    expect(r.record.device).toBeNull();
    expect(r.record.os).toBeNull();
    expect(r.record.transport).toBe('relay');
  });
});

describe('handleFeedback', () => {
  it('正しい送信は保存して 200。IP は保存しない', async () => {
    const e = env();
    const res = await handleFeedback(post({ platform: 'pc', message: 'いいアプリ', contact: 'me@example.com' }), e, 1000);
    expect(res.status).toBe(200);
    expect(await res.json()).toEqual({ ok: true });
    expect(e.db.inserts).toHaveLength(1);
    expect(e.db.inserts[0]).toEqual([1000, 'pc', 'いいアプリ', 'me@example.com', null, null, null, null, null]);
    expect(JSON.stringify(e.db.inserts)).not.toContain('203.0.113.5');
  });

  it('JSON でないものは受けない', async () => {
    const e = env();
    expect((await handleFeedback(post('{', {}), e)).status).toBe(400);
    expect((await handleFeedback(post({ platform: 'pc', message: 'x' }, { 'content-type': 'text/plain' }), e)).status).toBe(415);
    expect(e.db.inserts).toHaveLength(0);
  });

  it('大きすぎる本体は受けない', async () => {
    const e = env();
    const res = await handleFeedback(post({ platform: 'pc', message: 'x', pad: 'y'.repeat(40 * 1024) }), e);
    expect(res.status).toBe(413);
    expect(e.db.inserts).toHaveLength(0);
  });

  it('連続送信の制限にかかったら 429（接続元の IP で判定）', async () => {
    const keys: string[] = [];
    const e = env(new FakeD1(), {
      async limit({ key }) {
        keys.push(key);
        return { success: false };
      },
    });
    const res = await handleFeedback(post({ platform: 'pc', message: 'x' }), e);
    expect(res.status).toBe(429);
    expect(keys).toEqual(['203.0.113.5']);
    expect(e.db.inserts).toHaveLength(0);
  });

  it('データベースがない・保存に失敗したときはエラーを返す', async () => {
    expect((await handleFeedback(post({ platform: 'pc', message: 'x' }), {})).status).toBe(503);
    const db = new FakeD1();
    db.fail = true;
    expect((await handleFeedback(post({ platform: 'pc', message: 'x' }), env(db))).status).toBe(500);
  });

  it('入口: POST /feedback だけを受け、ほかの POST は 405 のまま', async () => {
    const e = env() as unknown as RelayEnv & { db: FakeD1 };
    const ok = await worker.fetch(post({ platform: 'android', message: 'hi' }), e);
    expect(ok.status).toBe(200);
    const other = await worker.fetch(new Request('https://relay.example/ws', { method: 'POST' }), e);
    expect(other.status).toBe(405);
  });
});

describe('deleteExpiredFeedback', () => {
  /** 消す SQL と期限を記録するだけの D1 モック */
  function deleting(changes: number) {
    const calls: { sql: string; args: unknown[] }[] = [];
    const db = {
      prepare: (sql: string) => ({
        bind: (...args: unknown[]) => ({
          run: async () => {
            calls.push({ sql, args });
            return { meta: { changes } };
          },
        }),
      }),
    };
    return { calls, env: { CODES_DB: db as unknown as D1Database } };
  }

  it('受け取った時刻が 365 日より前のものだけを消す', async () => {
    const { calls, env: e } = deleting(2);
    const now = Date.UTC(2028, 0, 1);
    expect(await deleteExpiredFeedback(e, now)).toBe(2);
    expect(FEEDBACK_RETENTION_MS).toBe(365 * 86_400_000);
    expect(calls).toEqual([
      { sql: 'DELETE FROM feedback WHERE created_at < ?1', args: [now - FEEDBACK_RETENTION_MS] },
    ]);
  });

  it('データベースがなければ何もしない', async () => {
    expect(await deleteExpiredFeedback({})).toBe(0);
  });

  it('定期実行から呼ばれる', async () => {
    const { calls, env: e } = deleting(0);
    await worker.scheduled({} as ScheduledController, e as unknown as RelayEnv);
    expect(calls).toHaveLength(1);
  });
});
