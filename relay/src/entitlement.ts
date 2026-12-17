/**
 * 外出先の通信の利用資格の確認（docs/protocol.md 12 節）
 * - 定期購入: Google Play Developer API purchases.subscriptionsv2.get
 * - 無料コード: D1 の codes 表（コードの SHA-256 だけを保存）
 * トークン・コード・deviceId の値はログに出さない。
 */
import { sha256Hex } from './protocol';

export type EntitlementMode = 'off' | 'log' | 'enforce';

/** 資格ヘッダー（base64url JSON）の最大長 */
export const MAX_ENTITLEMENT_HEADER_LENGTH = 4096;
/** 定期購入の再確認間隔（24 時間） */
export const PLAY_RECHECK_MS = 24 * 60 * 60 * 1000;

export const ENTITLEMENT_HEADER = 'X-LinkFlow-Entitlement';

export interface PlayEntitlementRequest {
  kind: 'play';
  packageName: string;
  productId: string;
  purchaseToken: string;
}

export interface CodeEntitlementRequest {
  kind: 'code';
  /** 正規化済み（大文字・ハイフンなし 16 文字） */
  code: string;
  deviceId: string;
}

export type EntitlementRequest = PlayEntitlementRequest | CodeEntitlementRequest;

/** 部屋に覚える資格（expiresAt は ms。null は期限なし） */
export interface StoredEntitlement {
  kind: 'play' | 'code';
  expiresAt: number | null;
  checkedAt: number;
  /** 定期購入の同一トークン判定用（トークンそのものではなくハッシュ） */
  tokenHash?: string;
}

export interface EntitlementEnv {
  ENTITLEMENT_MODE?: string;
  PLAY_PACKAGE_NAME?: string;
  GOOGLE_SERVICE_ACCOUNT_JSON?: string;
  CODES_DB?: D1Database;
}

export interface EntitlementDeps {
  fetch: typeof fetch;
  now: () => number;
}

const defaultDeps: EntitlementDeps = {
  fetch: (input, init) => globalThis.fetch(input, init),
  now: () => Date.now(),
};

/** 環境変数からモードを読む（不明な値は安全側ではなく既定の off） */
export function getEntitlementMode(env: EntitlementEnv): EntitlementMode {
  const v = (env.ENTITLEMENT_MODE ?? 'off').trim().toLowerCase();
  return v === 'log' || v === 'enforce' ? v : 'off';
}

// ---------------------------------------------------------------------------
// ヘッダーの解析
// ---------------------------------------------------------------------------

const TOKEN_REGEX = /^[A-Za-z0-9_.\-]{1,1024}$/;
const PRODUCT_REGEX = /^[A-Za-z0-9_.\-]{1,100}$/;
const PACKAGE_REGEX = /^[A-Za-z0-9_.]{1,150}$/;
const DEVICE_ID_REGEX = /^[A-Za-z0-9_.:\-]{1,128}$/;
const CODE_REGEX = /^[A-Z2-7]{16}$/;

/** コードを大文字・ハイフン／空白除去で正規化する。形式が違えば null */
export function normalizeCode(raw: unknown): string | null {
  if (typeof raw !== 'string' || raw.length > 64) return null;
  const n = raw.toUpperCase().replace(/[-\s]/g, '');
  return CODE_REGEX.test(n) ? n : null;
}

function decodeBase64UrlToString(value: string): string | null {
  if (!/^[A-Za-z0-9_-]+$/.test(value)) return null;
  try {
    let b64 = value.replace(/-/g, '+').replace(/_/g, '/');
    while (b64.length % 4 !== 0) b64 += '=';
    const bin = atob(b64);
    const bytes = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
    return new TextDecoder('utf-8', { fatal: true, ignoreBOM: false }).decode(bytes);
  } catch {
    return null;
  }
}

/** X-LinkFlow-Entitlement の値を解析・形式検証する。不正なら null */
export function parseEntitlementHeader(
  value: string | null | undefined,
): EntitlementRequest | null {
  if (typeof value !== 'string' || value.length === 0) return null;
  if (value.length > MAX_ENTITLEMENT_HEADER_LENGTH) return null;
  const json = decodeBase64UrlToString(value.trim());
  if (json === null) return null;
  let obj: unknown;
  try {
    obj = JSON.parse(json);
  } catch {
    return null;
  }
  if (typeof obj !== 'object' || obj === null) return null;
  const o = obj as Record<string, unknown>;
  if (o.v !== 1) return null;
  if (o.kind === 'play') {
    const { packageName, productId, purchaseToken } = o;
    if (
      typeof packageName === 'string' && PACKAGE_REGEX.test(packageName) &&
      typeof productId === 'string' && PRODUCT_REGEX.test(productId) &&
      typeof purchaseToken === 'string' && TOKEN_REGEX.test(purchaseToken)
    ) {
      return { kind: 'play', packageName, productId, purchaseToken };
    }
    return null;
  }
  if (o.kind === 'code') {
    const code = normalizeCode(o.code);
    const deviceId = o.deviceId;
    if (code && typeof deviceId === 'string' && DEVICE_ID_REGEX.test(deviceId)) {
      return { kind: 'code', code, deviceId };
    }
    return null;
  }
  return null;
}

// ---------------------------------------------------------------------------
// Google OAuth2（サービスアカウントの JWT）
// ---------------------------------------------------------------------------

export const GOOGLE_TOKEN_URL = 'https://oauth2.googleapis.com/token';
export const ANDROID_PUBLISHER_SCOPE = 'https://www.googleapis.com/auth/androidpublisher';

interface ServiceAccount {
  client_email: string;
  private_key: string;
  token_uri?: string;
}

function toBase64Url(bytes: Uint8Array): string {
  let bin = '';
  for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
  return btoa(bin).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

function utf8ToBase64Url(s: string): string {
  return toBase64Url(new TextEncoder().encode(s));
}

function pemToPkcs8(pem: string): ArrayBuffer {
  const b64 = pem
    .replace(/-----BEGIN [A-Z ]+-----/, '')
    .replace(/-----END [A-Z ]+-----/, '')
    .replace(/\s+/g, '');
  const bin = atob(b64);
  const bytes = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
  return bytes.buffer;
}

export function parseServiceAccount(json: string | undefined): ServiceAccount | null {
  if (!json) return null;
  try {
    const o = JSON.parse(json) as Partial<ServiceAccount>;
    if (typeof o.client_email === 'string' && typeof o.private_key === 'string') {
      return { client_email: o.client_email, private_key: o.private_key, token_uri: o.token_uri };
    }
  } catch {
    // 不正な JSON は未設定扱い
  }
  return null;
}

/** RS256 の JWT（OAuth2 のアサーション）を作る。iat/exp は秒 */
export async function createServiceAccountJwt(
  sa: ServiceAccount,
  nowMs: number,
): Promise<string> {
  const iat = Math.floor(nowMs / 1000);
  const header = { alg: 'RS256', typ: 'JWT' };
  const claims = {
    iss: sa.client_email,
    scope: ANDROID_PUBLISHER_SCOPE,
    aud: GOOGLE_TOKEN_URL,
    iat,
    exp: iat + 3600,
  };
  const signingInput =
    utf8ToBase64Url(JSON.stringify(header)) + '.' + utf8ToBase64Url(JSON.stringify(claims));
  const key = await crypto.subtle.importKey(
    'pkcs8',
    pemToPkcs8(sa.private_key),
    { name: 'RSASSA-PKCS1-v1_5', hash: 'SHA-256' },
    false,
    ['sign'],
  );
  const sig = await crypto.subtle.sign(
    'RSASSA-PKCS1-v1_5',
    key,
    new TextEncoder().encode(signingInput),
  );
  return signingInput + '.' + toBase64Url(new Uint8Array(sig));
}

let cachedAccessToken: { email: string; token: string; expiresAt: number } | null = null;

/** テスト用: アクセストークンのキャッシュを捨てる */
export function resetAccessTokenCache(): void {
  cachedAccessToken = null;
}

/** アクセストークンを取得する（期限の 60 秒前まで使い回す）。失敗時は null */
export async function getGoogleAccessToken(
  sa: ServiceAccount,
  deps: EntitlementDeps = defaultDeps,
): Promise<string | null> {
  const now = deps.now();
  if (
    cachedAccessToken &&
    cachedAccessToken.email === sa.client_email &&
    cachedAccessToken.expiresAt - 60_000 > now
  ) {
    return cachedAccessToken.token;
  }
  let assertion: string;
  try {
    assertion = await createServiceAccountJwt(sa, now);
  } catch {
    return null;
  }
  const body = new URLSearchParams({
    grant_type: 'urn:ietf:params:oauth:grant-type:jwt-bearer',
    assertion,
  });
  let res: Response;
  try {
    res = await deps.fetch(GOOGLE_TOKEN_URL, {
      method: 'POST',
      headers: { 'content-type': 'application/x-www-form-urlencoded' },
      body: body.toString(),
    });
  } catch {
    return null;
  }
  if (!res.ok) return null;
  try {
    const j = (await res.json()) as { access_token?: unknown; expires_in?: unknown };
    if (typeof j.access_token !== 'string') return null;
    const ttl = typeof j.expires_in === 'number' ? j.expires_in : 3600;
    cachedAccessToken = {
      email: sa.client_email,
      token: j.access_token,
      expiresAt: now + ttl * 1000,
    };
    return j.access_token;
  } catch {
    return null;
  }
}

// ---------------------------------------------------------------------------
// 定期購入の確認
// ---------------------------------------------------------------------------

const VALID_SUBSCRIPTION_STATES = new Set([
  'SUBSCRIPTION_STATE_ACTIVE',
  'SUBSCRIPTION_STATE_IN_GRACE_PERIOD',
  'SUBSCRIPTION_STATE_CANCELED',
]);

/** subscriptionsv2.get の応答から有効性と期限(ms)を判定する */
export function evaluateSubscriptionResponse(
  body: unknown,
  nowMs: number,
): { valid: true; expiresAt: number } | { valid: false } {
  if (typeof body !== 'object' || body === null) return { valid: false };
  const b = body as { subscriptionState?: unknown; lineItems?: unknown };
  if (typeof b.subscriptionState !== 'string' || !VALID_SUBSCRIPTION_STATES.has(b.subscriptionState)) {
    return { valid: false };
  }
  if (!Array.isArray(b.lineItems)) return { valid: false };
  let latest = 0;
  for (const item of b.lineItems) {
    const t = (item as { expiryTime?: unknown } | null)?.expiryTime;
    if (typeof t === 'string') {
      const ms = Date.parse(t);
      if (Number.isFinite(ms) && ms > latest) latest = ms;
    }
  }
  return latest > nowMs ? { valid: true, expiresAt: latest } : { valid: false };
}

export async function verifyPlaySubscription(
  env: EntitlementEnv,
  req: PlayEntitlementRequest,
  deps: EntitlementDeps = defaultDeps,
): Promise<StoredEntitlement | null> {
  const expectedPackage = env.PLAY_PACKAGE_NAME;
  if (!expectedPackage || req.packageName !== expectedPackage) return null;
  const sa = parseServiceAccount(env.GOOGLE_SERVICE_ACCOUNT_JSON);
  if (!sa) return null;
  const accessToken = await getGoogleAccessToken(sa, deps);
  if (!accessToken) return null;
  const url =
    'https://androidpublisher.googleapis.com/androidpublisher/v3/applications/' +
    `${encodeURIComponent(expectedPackage)}/purchases/subscriptionsv2/tokens/` +
    encodeURIComponent(req.purchaseToken);
  let res: Response;
  try {
    res = await deps.fetch(url, { headers: { authorization: `Bearer ${accessToken}` } });
  } catch {
    return null;
  }
  if (!res.ok) return null;
  let json: unknown;
  try {
    json = await res.json();
  } catch {
    return null;
  }
  const now = deps.now();
  const r = evaluateSubscriptionResponse(json, now);
  if (!r.valid) return null;
  return {
    kind: 'play',
    expiresAt: r.expiresAt,
    checkedAt: now,
    tokenHash: await sha256Hex(req.purchaseToken),
  };
}

// ---------------------------------------------------------------------------
// 無料コードの確認（D1）
// ---------------------------------------------------------------------------

interface CodeRow {
  device_id: string | null;
  expires_at: number | null;
  revoked: number;
}

/** コードの SHA-256（hex）。正規化済みの文字列を渡す */
export function hashCode(normalizedCode: string): Promise<string> {
  return sha256Hex(normalizedCode);
}

export async function verifyCode(
  env: EntitlementEnv,
  req: CodeEntitlementRequest,
  deps: EntitlementDeps = defaultDeps,
): Promise<StoredEntitlement | null> {
  const db = env.CODES_DB;
  if (!db) return null;
  const now = deps.now();
  const hash = await hashCode(req.code);
  const select = () =>
    db
      .prepare('SELECT device_id, expires_at, revoked FROM codes WHERE code_hash = ?1')
      .bind(hash)
      .first<CodeRow>();
  try {
    let row = await select();
    if (!row || row.revoked) return null;
    if (row.expires_at !== null && row.expires_at !== undefined && row.expires_at <= now) {
      return null;
    }
    if (row.device_id === null || row.device_id === undefined) {
      // 初回使用: 条件付き UPDATE で結び付ける（同時に来ても片方だけが成功する）
      const r = await db
        .prepare(
          'UPDATE codes SET device_id = ?1 WHERE code_hash = ?2 AND device_id IS NULL AND revoked = 0',
        )
        .bind(req.deviceId, hash)
        .run();
      if (!r.meta || r.meta.changes !== 1) {
        row = await select();
        if (!row || row.revoked || row.device_id !== req.deviceId) return null;
      }
    } else if (row.device_id !== req.deviceId) {
      return null;
    }
    return { kind: 'code', expiresAt: row.expires_at ?? null, checkedAt: now };
  } catch {
    return null;
  }
}

/** 資格リクエストを確認して部屋に覚える形にする。無効なら null */
export function verifyEntitlement(
  env: EntitlementEnv,
  req: EntitlementRequest,
  deps: EntitlementDeps = defaultDeps,
): Promise<StoredEntitlement | null> {
  return req.kind === 'play' ? verifyPlaySubscription(env, req, deps) : verifyCode(env, req, deps);
}

/** 部屋に覚えた資格がいま有効か（期限なしは常に有効） */
export function isStoredEntitlementValid(
  stored: StoredEntitlement | null | undefined,
  nowMs: number,
): boolean {
  if (!stored) return false;
  return stored.expiresAt === null || stored.expiresAt > nowMs;
}

/** 部屋の記憶を使って再問い合わせを省いてよいか（定期購入のみ・同じトークン・24 時間以内） */
export async function canReuseStored(
  stored: StoredEntitlement | null | undefined,
  req: EntitlementRequest,
  nowMs: number,
): Promise<boolean> {
  if (!stored || req.kind !== 'play' || stored.kind !== 'play') return false;
  if (!isStoredEntitlementValid(stored, nowMs)) return false;
  if (nowMs - stored.checkedAt >= PLAY_RECHECK_MS) return false;
  return stored.tokenHash === (await sha256Hex(req.purchaseToken));
}

export function entitlementRequiredResponse(): Response {
  return new Response(JSON.stringify({ ok: false, error: 'entitlement required' }), {
    status: 402,
    headers: { 'content-type': 'application/json; charset=utf-8' },
  });
}
