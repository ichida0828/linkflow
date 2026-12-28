/**
 * ユーザーからのご意見の受付（docs/protocol.md 14 節）
 * - POST /feedback（JSON）。認証なし・匿名で送れる
 * - D1 の feedback 表に保存する。IP アドレスや端末 ID は保存しない
 * - 連続送信は Workers の Rate Limiting（FEEDBACK_LIMITER）で抑える（バインディングがなければ制限しない）
 * - 受け取ってから 1 年を過ぎたものは、毎日の定期実行で消す（プライバシーポリシーの保存期間）
 * 本文・連絡先はログに出さない。
 */

/** 受け付ける本文の最大文字数 */
export const MAX_FEEDBACK_MESSAGE_LENGTH = 4000;
/** ご意見の保存期間（365 日） */
export const FEEDBACK_RETENTION_MS = 365 * 24 * 60 * 60 * 1000;
/** 連絡先の最大文字数 */
export const MAX_FEEDBACK_CONTACT_LENGTH = 200;
/** リクエスト本体の最大バイト数 */
export const MAX_FEEDBACK_BODY_BYTES = 32 * 1024;

export interface RateLimiter {
  limit(options: { key: string }): Promise<{ success: boolean }>;
}

export interface FeedbackEnv {
  CODES_DB?: D1Database;
  FEEDBACK_LIMITER?: RateLimiter;
}

export interface FeedbackRecord {
  platform: 'android' | 'pc';
  message: string;
  contact: string | null;
  appVersion: string | null;
  edition: string | null;
  device: string | null;
  os: string | null;
  transport: string | null;
}

type ParseResult = { ok: true; record: FeedbackRecord } | { ok: false; error: string };

/** 任意の短い文字列。空・型違いは null、長すぎるものは切り詰める。制御文字は取り除く */
function optionalText(value: unknown, max: number): string | null {
  if (typeof value !== 'string') return null;
  // eslint-disable-next-line no-control-regex
  const cleaned = value.replace(/[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F]/g, '').trim();
  if (!cleaned) return null;
  return cleaned.slice(0, max);
}

/** 受け取った JSON を検証して、保存する形にする */
export function parseFeedback(body: unknown): ParseResult {
  if (!body || typeof body !== 'object' || Array.isArray(body)) {
    return { ok: false, error: 'invalid body' };
  }
  const b = body as Record<string, unknown>;
  if (b.platform !== 'android' && b.platform !== 'pc') {
    return { ok: false, error: 'invalid platform' };
  }
  if (typeof b.message !== 'string') {
    return { ok: false, error: 'message required' };
  }
  // eslint-disable-next-line no-control-regex
  const message = b.message.replace(/[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F]/g, '').trim();
  if (!message) return { ok: false, error: 'message required' };
  if (message.length > MAX_FEEDBACK_MESSAGE_LENGTH) {
    return { ok: false, error: 'message too long' };
  }
  return {
    ok: true,
    record: {
      platform: b.platform,
      message,
      contact: optionalText(b.contact, MAX_FEEDBACK_CONTACT_LENGTH),
      appVersion: optionalText(b.appVersion, 32),
      edition: optionalText(b.edition, 16),
      device: optionalText(b.device, 100),
      os: optionalText(b.os, 64),
      transport: optionalText(b.transport, 16),
    },
  };
}

/** 保存期間を過ぎたご意見を消し、消した件数を返す。失敗は呼び出し元へ伝え、次の日にまた試す */
export async function deleteExpiredFeedback(env: FeedbackEnv, now = Date.now()): Promise<number> {
  if (!env.CODES_DB) return 0;
  const result = await env.CODES_DB.prepare('DELETE FROM feedback WHERE created_at < ?1')
    .bind(now - FEEDBACK_RETENTION_MS)
    .run();
  return result.meta.changes;
}

function json(status: number, body: unknown): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'content-type': 'application/json; charset=utf-8' },
  });
}

export async function handleFeedback(request: Request, env: FeedbackEnv, now = Date.now()): Promise<Response> {
  if (!env.CODES_DB) return json(503, { ok: false, error: 'feedback unavailable' });

  const contentType = request.headers.get('content-type') ?? '';
  if (!contentType.toLowerCase().includes('application/json')) {
    return json(415, { ok: false, error: 'content-type must be application/json' });
  }
  const declared = Number(request.headers.get('content-length') ?? '0');
  if (declared > MAX_FEEDBACK_BODY_BYTES) return json(413, { ok: false, error: 'body too large' });

  // 連続送信の制限（同じ接続元からの送信回数）。IP は制限の判定にだけ使い、保存しない
  if (env.FEEDBACK_LIMITER) {
    const key = request.headers.get('cf-connecting-ip') ?? 'unknown';
    const { success } = await env.FEEDBACK_LIMITER.limit({ key });
    if (!success) return json(429, { ok: false, error: 'too many requests' });
  }

  const text = await request.text();
  if (new TextEncoder().encode(text).byteLength > MAX_FEEDBACK_BODY_BYTES) {
    return json(413, { ok: false, error: 'body too large' });
  }
  let body: unknown;
  try {
    body = JSON.parse(text);
  } catch {
    return json(400, { ok: false, error: 'invalid json' });
  }
  const parsed = parseFeedback(body);
  if (!parsed.ok) return json(400, { ok: false, error: parsed.error });

  const r = parsed.record;
  try {
    await env.CODES_DB.prepare(
      'INSERT INTO feedback (created_at, platform, message, contact, app_version, edition, device, os, transport) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)',
    )
      .bind(now, r.platform, r.message, r.contact, r.appVersion, r.edition, r.device, r.os, r.transport)
      .run();
  } catch {
    return json(500, { ok: false, error: 'save failed' });
  }
  return json(200, { ok: true });
}
