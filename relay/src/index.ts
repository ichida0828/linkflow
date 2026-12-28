import { HEALTH_RESPONSE, roomObjectName, validateWsParams } from './protocol';
import {
  ENTITLEMENT_HEADER,
  entitlementRequiredResponse,
  getEntitlementMode,
  parseEntitlementHeader,
} from './entitlement';
import { deleteExpiredFeedback, handleFeedback } from './feedback';
import { RelayRoom, type RelayEnv } from './relayRoom';

export { RelayRoom };
export type { RelayEnv };

function jsonResponse(status: number, body: unknown): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'content-type': 'application/json; charset=utf-8' },
  });
}

/**
 * LinkFlow 軽量 WebSocket 中継サーバー Worker エントリ
 * - GET /health: 疎通確認
 * - GET /ws?room=<roomId>&role=pc|android (Authorization: Bearer <authProof>): Durable Object へ転送
 * - POST /feedback: ユーザーからのご意見を D1 に保存（docs/protocol.md 14 節）
 * - 定期実行（毎日）: 保存期間を過ぎたご意見を消す
 */
export default {
  async fetch(request: Request, env: RelayEnv): Promise<Response> {
    if (request.method === 'POST' && new URL(request.url).pathname === '/feedback') {
      return handleFeedback(request, env);
    }

    if (request.method !== 'GET') {
      return jsonResponse(405, { ok: false, error: 'method not allowed' });
    }

    const url = new URL(request.url);

    if (url.pathname === '/health') {
      return jsonResponse(200, HEALTH_RESPONSE);
    }

    if (url.pathname !== '/ws') {
      return jsonResponse(404, { ok: false, error: 'not found' });
    }

    // 無効リクエストで Durable Object を起こさないようエントリ側で先に検証する
    const validated = validateWsParams(url, request.headers.get('Authorization'));
    if (!validated.ok) {
      return jsonResponse(validated.status, { ok: false, error: validated.error });
    }

    const upgradeHeader = request.headers.get('Upgrade');
    if (upgradeHeader?.toLowerCase() !== 'websocket') {
      return jsonResponse(426, { ok: false, error: 'Upgrade: websocket required' });
    }

    // 資格確認（off のときは何も触らない）。android は資格ヘッダーの形式を先に確かめ、
    // enforce で形式が不正・なしなら DO を起こさず 402 を返す。PC の判定は部屋の記憶が要るので DO 側で行う
    // ペアリング用の部屋は資格を問わない（代わりに部屋の側で時間と量を絞る）
    if (
      validated.purpose !== 'pair' &&
      getEntitlementMode(env) === 'enforce' &&
      validated.role === 'android'
    ) {
      if (!parseEntitlementHeader(request.headers.get(ENTITLEMENT_HEADER))) {
        return entitlementRequiredResponse();
      }
    }

    const roomObjectId = env.RELAY_ROOM.idFromName(roomObjectName(validated.roomId, validated.purpose));
    const stub = env.RELAY_ROOM.get(roomObjectId);
    return stub.fetch(request);
  },

  async scheduled(_controller: ScheduledController, env: RelayEnv): Promise<void> {
    const deleted = await deleteExpiredFeedback(env);
    console.log(`feedback[retention] deleted=${deleted}`);
  },
};
