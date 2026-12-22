/**
 * LinkFlow 中継サーバー共通プロトコル定義・バリデーション
 * Cloudflare Workers / Durable Objects とローカルテスト用モックサーバーの双方で共有する。
 */

export const HEALTH_RESPONSE = {
  ok: true,
  service: 'linkflow-relay',
  version: 1,
} as const;

/** 中継できる単一バイナリフレームの最大サイズ（2 MiB） */
export const MAX_PAYLOAD_BYTES = 2 * 1024 * 1024;

/** roomId / authProof に許可する形式（小文字 16 進 64 桁 = 32 bytes） */
export const HEX_64_REGEX = /^[0-9a-f]{64}$/;

export type RelayRole = 'pc' | 'android';

/** 部屋の用途。'pair' は QR の合言葉で入る、ペアリング専用の短い部屋 */
export type RelayPurpose = 'session' | 'pair';

/** ペアリング用の部屋を開いておける時間（QR の合言葉は 5 分。時計のずれ分を足す） */
export const PAIR_ROOM_LIFETIME_MS = 6 * 60 * 1000;

/** ペアリング用の部屋で中継できる合計バイト数（登録のやり取りは数 KB なので十分小さく） */
export const PAIR_ROOM_MAX_BYTES = 256 * 1024;

export interface RelayStatusMessage {
  relay: 'status';
  peerOnline: boolean;
}

export type WsParamValidationResult =
  | {
      ok: true;
      roomId: string;
      role: RelayRole;
      authProof: string;
      purpose: RelayPurpose;
    }
  | {
      ok: false;
      status: 400 | 401;
      error: string;
    };

/** roomId が 64 桁小文字 hex か検証する */
export function isValidRoomId(roomId: string | null | undefined): roomId is string {
  return typeof roomId === 'string' && HEX_64_REGEX.test(roomId);
}

/** role が 'pc' または 'android' か検証する */
export function isValidRole(role: string | null | undefined): role is RelayRole {
  return role === 'pc' || role === 'android';
}

/** 相手側の role を返す */
export function peerRoleOf(role: RelayRole): RelayRole {
  return role === 'pc' ? 'android' : 'pc';
}

/** Authorization: Bearer <authProof> から authProof を抽出し形式検証する */
export function extractBearerAuthProof(
  authorizationHeader: string | null | undefined,
): string | null {
  if (typeof authorizationHeader !== 'string') {
    return null;
  }
  const match = authorizationHeader.trim().match(/^Bearer\s+([^\s]+)$/i);
  if (!match) {
    return null;
  }
  const token = match[1];
  return HEX_64_REGEX.test(token) ? token : null;
}

/** /ws リクエストのクエリと Authorization ヘッダを検証する */
export function validateWsParams(
  url: URL,
  authorizationHeader: string | null | undefined,
): WsParamValidationResult {
  // セキュリティ要件: authProof を URL クエリ文字列に含めることは禁止
  if (url.searchParams.has('authProof')) {
    return {
      ok: false,
      status: 400,
      error: 'authProof must be sent via Authorization header',
    };
  }

  const roomId = url.searchParams.get('room');
  if (!isValidRoomId(roomId)) {
    return {
      ok: false,
      status: 400,
      error: 'invalid room parameter',
    };
  }

  const role = url.searchParams.get('role');
  if (!isValidRole(role)) {
    return {
      ok: false,
      status: 400,
      error: 'invalid role parameter',
    };
  }

  const purposeParam = url.searchParams.get('purpose');
  if (purposeParam !== null && purposeParam !== 'pair') {
    return {
      ok: false,
      status: 400,
      error: 'invalid purpose parameter',
    };
  }
  const purpose: RelayPurpose = purposeParam === 'pair' ? 'pair' : 'session';

  const authProof = extractBearerAuthProof(authorizationHeader);
  if (!authProof) {
    return {
      ok: false,
      status: 401,
      error: 'missing or invalid Authorization Bearer token',
    };
  }

  return {
    ok: true,
    roomId,
    role,
    authProof,
    purpose,
  };
}

/** Durable Object の名前。ペアリング用の部屋は通常の部屋と混ざらないよう別の名前にする */
export function roomObjectName(roomId: string, purpose: RelayPurpose): string {
  return purpose === 'pair' ? `pair:${roomId}` : roomId;
}

/** 相手在室通知テキスト JSON を生成する */
export function formatRelayStatus(peerOnline: boolean): string {
  const payload: RelayStatusMessage = {
    relay: 'status',
    peerOnline,
  };
  return JSON.stringify(payload);
}

/** Web Crypto API を用いて入力文字列の SHA-256 hex（小文字 64 桁）を返す */
export async function sha256Hex(input: string): Promise<string> {
  const subtle = (
    globalThis as unknown as {
      crypto: {
        subtle: {
          digest(algorithm: string, data: Uint8Array): Promise<ArrayBuffer>;
        };
      };
    }
  ).crypto.subtle;
  const bytes = new TextEncoder().encode(input);
  const digest = await subtle.digest('SHA-256', bytes);
  const view = new Uint8Array(digest);
  let hex = '';
  for (let i = 0; i < view.length; i++) {
    hex += view[i].toString(16).padStart(2, '0');
  }
  return hex;
}
