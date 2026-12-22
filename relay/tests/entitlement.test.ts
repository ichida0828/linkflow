import { webcrypto } from 'node:crypto';
import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import worker, { type RelayEnv } from '../src/index';
import {
  canReuseStored,
  createServiceAccountJwt,
  evaluateSubscriptionResponse,
  getEntitlementMode,
  hashCode,
  normalizeCode,
  parseEntitlementHeader,
  resetAccessTokenCache,
  verifyCode,
  verifyEntitlement,
  type EntitlementDeps,
  type EntitlementEnv,
} from '../src/entitlement';
import { RelayRoom } from '../src/relayRoom';

const ROOM = 'b'.repeat(64);
const PROOF = '3'.repeat(64);
const NOW = Date.UTC(2026, 11, 18, 0, 0, 0);
const DAY = 24 * 60 * 60 * 1000;
const CODE = 'ABCD-EFGH-JKLM-NPQR';

function header(obj: unknown): string {
  return Buffer.from(JSON.stringify(obj), 'utf8').toString('base64url');
}
const playHeader = (token = 'tok_123.abc') =>
  header({ v: 1, kind: 'play', packageName: 'app.linkflow', productId: 'linkflow_cloud', purchaseToken: token });
const codeHeader = (code = CODE, deviceId = 'dev-1') =>
  header({ v: 1, kind: 'code', code, deviceId });

// ---------------------------------------------------------------------------
// モック
// ---------------------------------------------------------------------------

interface CodeRowFake {
  device_id: string | null;
  expires_at: number | null;
  revoked: number;
}

/** codes 表だけを扱う最小の D1 モック */
class FakeD1 {
  readonly rows = new Map<string, CodeRowFake>();
  readonly updates: string[] = [];
  /** true なら UPDATE 前に別端末が先に結び付けた状況を作る */
  raceDeviceId: string | null = null;

  prepare(sql: string) {
    const self = this;
    return {
      bind(...args: unknown[]) {
        return {
          async first<T>(): Promise<T | null> {
            const row = self.rows.get(args[0] as string);
            return (row ? { ...row } : null) as T | null;
          },
          async run() {
            self.updates.push(sql);
            const [deviceId, hash] = args as [string, string];
            const row = self.rows.get(hash);
            if (self.raceDeviceId && row && row.device_id === null) {
              row.device_id = self.raceDeviceId;
            }
            if (row && row.device_id === null && row.revoked === 0) {
              row.device_id = deviceId;
              return { meta: { changes: 1 } };
            }
            return { meta: { changes: 0 } };
          },
        };
      },
    };
  }
}

async function addCode(db: FakeD1, code: string, row: Partial<CodeRowFake> = {}) {
  db.rows.set(await hashCode(normalizeCode(code)!), {
    device_id: null,
    expires_at: null,
    revoked: 0,
    ...row,
  });
}

async function makeServiceAccount() {
  const kp = await webcrypto.subtle.generateKey(
    { name: 'RSASSA-PKCS1-v1_5', modulusLength: 2048, publicExponent: new Uint8Array([1, 0, 1]), hash: 'SHA-256' },
    true,
    ['sign', 'verify'],
  );
  const pkcs8 = Buffer.from(await webcrypto.subtle.exportKey('pkcs8', kp.privateKey)).toString('base64');
  const pem = `-----BEGIN PRIVATE KEY-----\n${pkcs8.match(/.{1,64}/g)!.join('\n')}\n-----END PRIVATE KEY-----\n`;
  return { publicKey: kp.publicKey, sa: { client_email: 'svc@example.iam.gserviceaccount.com', private_key: pem } };
}

interface FetchLog {
  tokenCalls: number;
  playCalls: string[];
}

/** Google の 2 つの URL に答える fetch モック */
function makeFetch(
  playBody: unknown,
  playStatus = 200,
): { deps: EntitlementDeps; log: FetchLog } {
  const log: FetchLog = { tokenCalls: 0, playCalls: [] };
  const fetchMock = async (input: RequestInfo | URL, init?: RequestInit): Promise<Response> => {
    const url = String(input);
    if (url === 'https://oauth2.googleapis.com/token') {
      log.tokenCalls++;
      expect(String(init?.body)).toContain('grant_type=');
      return new Response(JSON.stringify({ access_token: 'at-1', expires_in: 3600 }), { status: 200 });
    }
    log.playCalls.push(url);
    expect((init?.headers as Record<string, string>).authorization).toBe('Bearer at-1');
    return new Response(JSON.stringify(playBody), { status: playStatus });
  };
  return { deps: { fetch: fetchMock as typeof fetch, now: () => NOW }, log };
}

const activeBody = (offsetMs = 10 * DAY, state = 'SUBSCRIPTION_STATE_ACTIVE') => ({
  subscriptionState: state,
  lineItems: [{ productId: 'linkflow_cloud', expiryTime: new Date(NOW + offsetMs).toISOString() }],
});

// DO のテスト用最小フェイク
class FakeWs {
  tags: string[] = [];
  private att: unknown = null;
  sent: unknown[] = [];
  send(d: unknown) { this.sent.push(d); }
  close() {}
  serializeAttachment(v: unknown) { this.att = v; }
  deserializeAttachment() { return this.att; }
}
class FakeState {
  map = new Map<string, unknown>();
  socks: FakeWs[] = [];
  storage = {
    get: async (k: string) => this.map.get(k),
    put: async (k: string, v: unknown) => { this.map.set(k, v); },
    delete: async (k: string) => this.map.delete(k),
    setAlarm: async (_t: number) => {},
    deleteAll: async () => { this.map.clear(); },
  };
  setWebSocketAutoResponse() {}
  acceptWebSocket(ws: FakeWs, tags: string[] = []) { ws.tags.push(...tags); this.socks.push(ws); }
  getWebSockets(tag?: string) { return tag ? this.socks.filter((s) => s.tags.includes(tag)) : [...this.socks]; }
}

// ---------------------------------------------------------------------------
// 単体
// ---------------------------------------------------------------------------

describe('資格ヘッダーの解析', () => {
  it('play / code を受け付け、コードを正規化する', () => {
    expect(parseEntitlementHeader(playHeader())).toMatchObject({ kind: 'play', packageName: 'app.linkflow' });
    expect(parseEntitlementHeader(codeHeader('abcd-efgh-jklm-npqr'))).toEqual({
      kind: 'code', code: 'ABCDEFGHJKLMNPQR', deviceId: 'dev-1',
    });
  });

  it('不正な形式・長さ・バージョンを拒否する', () => {
    expect(parseEntitlementHeader(null)).toBeNull();
    expect(parseEntitlementHeader('')).toBeNull();
    expect(parseEntitlementHeader('%%%')).toBeNull();
    expect(parseEntitlementHeader(header('str'))).toBeNull();
    expect(parseEntitlementHeader(header({ v: 2, kind: 'play' }))).toBeNull();
    expect(parseEntitlementHeader(header({ v: 1, kind: 'other' }))).toBeNull();
    expect(parseEntitlementHeader(codeHeader('ABCD-EFGH-JKLM-NPQ1'))).toBeNull(); // 1 は base32 外
    expect(parseEntitlementHeader(codeHeader(CODE, 'bad id!'))).toBeNull();
    expect(parseEntitlementHeader(playHeader('x'.repeat(2000)))).toBeNull();
    expect(parseEntitlementHeader('a'.repeat(5000))).toBeNull();
  });

  it('モードの読み取り（不明な値は off）', () => {
    expect(getEntitlementMode({})).toBe('off');
    expect(getEntitlementMode({ ENTITLEMENT_MODE: 'LOG' })).toBe('log');
    expect(getEntitlementMode({ ENTITLEMENT_MODE: 'enforce' })).toBe('enforce');
    expect(getEntitlementMode({ ENTITLEMENT_MODE: 'x' })).toBe('off');
  });
});

describe('JWT と Google 応答の判定', () => {
  it('RS256 の JWT を作り、署名が検証できる', async () => {
    const { sa, publicKey } = await makeServiceAccount();
    const jwt = await createServiceAccountJwt(sa, NOW);
    const [h, c, s] = jwt.split('.');
    expect(JSON.parse(Buffer.from(h, 'base64url').toString())).toEqual({ alg: 'RS256', typ: 'JWT' });
    const claims = JSON.parse(Buffer.from(c, 'base64url').toString());
    expect(claims).toMatchObject({
      iss: sa.client_email,
      scope: 'https://www.googleapis.com/auth/androidpublisher',
      aud: 'https://oauth2.googleapis.com/token',
      iat: NOW / 1000,
      exp: NOW / 1000 + 3600,
    });
    const ok = await webcrypto.subtle.verify(
      'RSASSA-PKCS1-v1_5', publicKey, Buffer.from(s, 'base64url'), new TextEncoder().encode(`${h}.${c}`),
    );
    expect(ok).toBe(true);
  });

  it('有効な状態は ACTIVE / IN_GRACE_PERIOD / CANCELED（期限前）だけ', () => {
    for (const st of ['SUBSCRIPTION_STATE_ACTIVE', 'SUBSCRIPTION_STATE_IN_GRACE_PERIOD', 'SUBSCRIPTION_STATE_CANCELED']) {
      expect(evaluateSubscriptionResponse(activeBody(DAY, st), NOW)).toEqual({ valid: true, expiresAt: NOW + DAY });
    }
    for (const st of ['SUBSCRIPTION_STATE_EXPIRED', 'SUBSCRIPTION_STATE_ON_HOLD', 'SUBSCRIPTION_STATE_PAUSED']) {
      expect(evaluateSubscriptionResponse(activeBody(DAY, st), NOW).valid).toBe(false);
    }
    // 期限切れの CANCELED
    expect(evaluateSubscriptionResponse(activeBody(-1000, 'SUBSCRIPTION_STATE_CANCELED'), NOW).valid).toBe(false);
    expect(evaluateSubscriptionResponse({ subscriptionState: 'SUBSCRIPTION_STATE_ACTIVE' }, NOW).valid).toBe(false);
    expect(evaluateSubscriptionResponse(null, NOW).valid).toBe(false);
  });
});

describe('定期購入の確認（fetch モック）', () => {
  let env: EntitlementEnv;
  beforeEach(async () => {
    resetAccessTokenCache();
    const { sa } = await makeServiceAccount();
    env = { PLAY_PACKAGE_NAME: 'app.linkflow', GOOGLE_SERVICE_ACCOUNT_JSON: JSON.stringify(sa) };
  });

  it('有効な購入を認め、API の URL とアクセストークンの使い回しが正しい', async () => {
    const { deps, log } = makeFetch(activeBody());
    const req = parseEntitlementHeader(playHeader('tok-1.a_b'))!;
    const r1 = await verifyEntitlement(env, req, deps);
    expect(r1).toMatchObject({ kind: 'play', expiresAt: NOW + 10 * DAY, checkedAt: NOW });
    await verifyEntitlement(env, req, deps);
    expect(log.tokenCalls).toBe(1);
    expect(log.playCalls[0]).toBe(
      'https://androidpublisher.googleapis.com/androidpublisher/v3/applications/app.linkflow/purchases/subscriptionsv2/tokens/tok-1.a_b',
    );
  });

  it('パッケージ名の不一致・秘密未設定・API エラー・無効状態は拒否', async () => {
    const { deps } = makeFetch(activeBody());
    const other = parseEntitlementHeader(
      header({ v: 1, kind: 'play', packageName: 'evil.app', productId: 'p', purchaseToken: 't' }),
    )!;
    expect(await verifyEntitlement(env, other, deps)).toBeNull();
    const req = parseEntitlementHeader(playHeader())!;
    expect(await verifyEntitlement({ ...env, GOOGLE_SERVICE_ACCOUNT_JSON: undefined }, req, deps)).toBeNull();
    expect(await verifyEntitlement(env, req, makeFetch({}, 404).deps)).toBeNull();
    expect(await verifyEntitlement(env, req, makeFetch(activeBody(DAY, 'SUBSCRIPTION_STATE_EXPIRED')).deps)).toBeNull();
  });

  it('24 時間以内・同じトークンのときだけ記憶を使い回す', async () => {
    const req = parseEntitlementHeader(playHeader())!;
    const { deps } = makeFetch(activeBody());
    const stored = (await verifyEntitlement(env, req, deps))!;
    expect(await canReuseStored(stored, req, NOW + DAY - 1)).toBe(true);
    expect(await canReuseStored(stored, req, NOW + DAY)).toBe(false);
    const another = parseEntitlementHeader(playHeader('other-token'))!;
    expect(await canReuseStored(stored, another, NOW + 1)).toBe(false);
  });
});

describe('無料コードの確認（D1 モック）', () => {
  it('正規化: 小文字・ハイフンなし・空白でも同じハッシュ', async () => {
    expect(normalizeCode(' abcd-efgh jklm-npqr ')).toBe('ABCDEFGHJKLMNPQR');
    expect(normalizeCode('short')).toBeNull();
    expect(await hashCode('ABCDEFGHJKLMNPQR')).toMatch(/^[0-9a-f]{64}$/);
  });

  const deps: EntitlementDeps = { fetch: globalThis.fetch, now: () => NOW };
  const req = (deviceId = 'dev-1') => parseEntitlementHeader(codeHeader(CODE, deviceId))! as Extract<
    ReturnType<typeof parseEntitlementHeader>, { kind: 'code' }
  >;

  it('初回で結び付け、同じ端末は通り、別の端末は拒否', async () => {
    const db = new FakeD1();
    await addCode(db, CODE);
    const env = { CODES_DB: db as unknown as D1Database };
    expect(await verifyCode(env, req('dev-1'), deps)).toMatchObject({ kind: 'code', expiresAt: null });
    expect(await verifyCode(env, req('dev-1'), deps)).not.toBeNull();
    expect(await verifyCode(env, req('dev-2'), deps)).toBeNull();
    expect(db.updates.length).toBe(1); // 2 回目以降は UPDATE しない
  });

  it('競合: 先に別端末が結び付けていたら拒否、同じ端末なら通す', async () => {
    const db = new FakeD1();
    await addCode(db, CODE);
    db.raceDeviceId = 'dev-2';
    const env = { CODES_DB: db as unknown as D1Database };
    expect(await verifyCode(env, req('dev-1'), deps)).toBeNull();
    expect(await verifyCode(env, req('dev-2'), deps)).not.toBeNull();
  });

  it('期限・取り消し・未登録・D1 なしを拒否', async () => {
    const db = new FakeD1();
    const env = { CODES_DB: db as unknown as D1Database };
    expect(await verifyCode(env, req(), deps)).toBeNull(); // 未登録
    await addCode(db, CODE, { expires_at: NOW - 1 });
    expect(await verifyCode(env, req(), deps)).toBeNull(); // 期限切れ
    await addCode(db, CODE, { expires_at: NOW + DAY });
    expect(await verifyCode(env, req(), deps)).toMatchObject({ expiresAt: NOW + DAY });
    await addCode(db, CODE, { revoked: 1 });
    expect(await verifyCode(env, req(), deps)).toBeNull(); // 取り消し
    expect(await verifyCode({}, req(), deps)).toBeNull();
  });
});

// ---------------------------------------------------------------------------
// Worker / DO のモード別の動き
// ---------------------------------------------------------------------------

describe('mode ごとの 402 / 通過と PC の入室', () => {
  const OriginalResponse = globalThis.Response;
  beforeAll(() => {
    const g = globalThis as unknown as Record<string, unknown>;
    g.WebSocketPair = class {
      0 = new FakeWs();
      1 = new FakeWs();
    };
    g.WebSocketRequestResponsePair = class {};
    g.Response = class {
      constructor(body?: BodyInit | null, init?: ResponseInit & { webSocket?: unknown }) {
        if (init?.status === 101) {
          return { status: 101, webSocket: init.webSocket, ok: false, headers: new Headers() } as unknown as Response;
        }
        return new OriginalResponse(body, init);
      }
    };
  });
  afterAll(() => {
    const g = globalThis as unknown as Record<string, unknown>;
    g.Response = OriginalResponse;
    delete g.WebSocketPair;
    delete g.WebSocketRequestResponsePair;
    vi.restoreAllMocks();
  });

  function setup(extra: Partial<EntitlementEnv>) {
    const state = new FakeState();
    const env = { ...extra } as unknown as RelayEnv;
    const room = new RelayRoom(state as unknown as ConstructorParameters<typeof RelayRoom>[0], env);
    let doWoken = 0;
    env.RELAY_ROOM = {
      idFromName: (n: string) => n as unknown as DurableObjectId,
      get: () => ({ fetch: (r: Request) => { doWoken++; return room.fetch(r); } }),
    } as unknown as DurableObjectNamespace;
    return { state, env, woken: () => doWoken };
  }

  const wsReq = (role: 'pc' | 'android', ent?: string) =>
    new Request(`https://relay.example/ws?room=${ROOM}&role=${role}`, {
      headers: {
        Authorization: `Bearer ${PROOF}`,
        Upgrade: 'websocket',
        ...(ent ? { 'X-LinkFlow-Entitlement': ent } : {}),
      },
    });

  async function codeEnv(mode: string) {
    const db = new FakeD1();
    await addCode(db, CODE);
    return { ENTITLEMENT_MODE: mode, CODES_DB: db as unknown as D1Database };
  }

  it('off: ヘッダーなしでも今までどおり通り、D1 にも触らない', async () => {
    const touched = vi.fn();
    const db = { prepare: touched } as unknown as D1Database;
    const { env } = setup({ ENTITLEMENT_MODE: 'off', CODES_DB: db });
    expect((await worker.fetch(wsReq('android'), env)).status).toBe(101);
    expect((await worker.fetch(wsReq('pc'), env)).status).toBe(101);
    // 無指定も off
    const s2 = setup({});
    expect((await worker.fetch(wsReq('pc'), s2.env)).status).toBe(101);
    expect(touched).not.toHaveBeenCalled();
  });

  it('enforce: android はヘッダーなし・不正なら DO を起こさず 402', async () => {
    const s = setup(await codeEnv('enforce'));
    const res = await worker.fetch(wsReq('android'), s.env);
    expect(res.status).toBe(402);
    expect(await res.json()).toEqual({ ok: false, error: 'entitlement required' });
    expect((await worker.fetch(wsReq('android', 'garbage!'), s.env)).status).toBe(402);
    expect(s.woken()).toBe(0);
  });

  it('enforce: 無効なコードは 402、有効なら通り、部屋に資格が覚えられる', async () => {
    const s = setup(await codeEnv('enforce'));
    const bad = header({ v: 1, kind: 'code', code: 'ZZZZ-ZZZZ-ZZZZ-ZZZZ', deviceId: 'dev-1' });
    expect((await worker.fetch(wsReq('android', bad), s.env)).status).toBe(402);
    expect(s.state.map.get('entitlement')).toBeUndefined();
    expect((await worker.fetch(wsReq('android', codeHeader()), s.env)).status).toBe(101);
    expect(s.state.map.get('entitlement')).toMatchObject({ kind: 'code', expiresAt: null });
  });

  it('enforce: ペアリング用の部屋（purpose=pair）は資格なしで両方入れ、通常の部屋とは別の部屋になる', async () => {
    const s = setup(await codeEnv('enforce'));
    const names: string[] = [];
    const ns = s.env.RELAY_ROOM as unknown as { idFromName: (n: string) => unknown };
    const orig = ns.idFromName;
    ns.idFromName = (n: string) => { names.push(n); return orig(n); };
    const pairReq = (role: 'pc' | 'android') =>
      new Request(`https://relay.example/ws?room=${ROOM}&role=${role}&purpose=pair`, {
        headers: { Authorization: `Bearer ${PROOF}`, Upgrade: 'websocket' },
      });
    expect((await worker.fetch(pairReq('pc'), s.env)).status).toBe(101);
    expect((await worker.fetch(pairReq('android'), s.env)).status).toBe(101);
    expect(names).toEqual([`pair:${ROOM}`, `pair:${ROOM}`]);
    expect(s.state.map.get('entitlement')).toBeUndefined();
  });

  it('enforce: PC は資格のない部屋に入れず、android が資格付きで入った後は入れる', async () => {
    const s = setup(await codeEnv('enforce'));
    expect((await worker.fetch(wsReq('pc'), s.env)).status).toBe(402);
    await worker.fetch(wsReq('android', codeHeader()), s.env);
    expect((await worker.fetch(wsReq('pc'), s.env)).status).toBe(101);
  });

  it('enforce: 部屋の資格が期限切れなら PC は入れないが、接続中のソケットは閉じない', async () => {
    const s = setup(await codeEnv('enforce'));
    await worker.fetch(wsReq('android', codeHeader()), s.env);
    const androidWs = s.state.socks[0];
    s.state.map.set('entitlement', { kind: 'play', expiresAt: Date.now() - 1000, checkedAt: Date.now() - 2000 });
    expect((await worker.fetch(wsReq('pc'), s.env)).status).toBe(402);
    expect((androidWs as unknown as { att: unknown }).att).not.toMatchObject({ closed: true });
  });

  it('log: 資格がなくても止めず、値を含まない件数だけを出す', async () => {
    const logs: string[] = [];
    vi.spyOn(console, 'log').mockImplementation((...a: unknown[]) => { logs.push(a.join(' ')); });
    const s = setup(await codeEnv('log'));
    expect((await worker.fetch(wsReq('android'), s.env)).status).toBe(101);
    expect((await worker.fetch(wsReq('android', codeHeader()), s.env)).status).toBe(101);
    expect(logs.some((l) => l.includes('result=denied'))).toBe(true);
    expect(logs.some((l) => l.includes('result=ok'))).toBe(true);
    for (const l of logs) {
      expect(l).not.toContain(CODE);
      expect(l).not.toContain('dev-1');
    }
  });
});
