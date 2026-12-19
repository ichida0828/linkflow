import { WS_KEEPALIVE_INTERVAL_MS } from './protocol';

/** スマートフォンが予告した時刻から、遅れを許す時間 */
export const KEEPALIVE_GRACE_MS = 3_000;
/** 予告どおりに連絡が来なかったときの ping の応答期限（切れている見込みが高い） */
export const KEEPALIVE_OVERDUE_ANSWER_MS = 5_000;
/** ふだんの ping の応答期限（スマートフォンが省電力中で遅れることがある） */
export const KEEPALIVE_ANSWER_MS = 10_000;

export type KeepaliveAction = 'none' | 'ping' | 'terminate';

/**
 * 直結 WebSocket の生存確認で、次に何をするかを決める純粋関数。
 * 切れた TCP は OS があきらめるまで数十秒気づけず、その間は中継にもつながらないので、
 * ping に期限までに答えがなければ自分から切る。
 */
export function decideKeepalive(input: {
  now: number;
  /** 最後に相手から何か届いた時刻 */
  lastInboundAt: number;
  /** 応答待ちの ping を送った時刻（待っていなければ null） */
  pingSentAt: number | null;
  /** 相手が予告した「次に ping を送るまでの時間」（古い版は予告しないので null） */
  nextPingInMs: number | null;
  intervalMs?: number;
}): KeepaliveAction {
  const idleLimit = (input.intervalMs ?? WS_KEEPALIVE_INTERVAL_MS) * 2;
  const announcedLimit = input.nextPingInMs === null ? Infinity : input.nextPingInMs + KEEPALIVE_GRACE_MS;
  if (input.pingSentAt !== null) {
    const answerLimit = announcedLimit < idleLimit ? KEEPALIVE_OVERDUE_ANSWER_MS : KEEPALIVE_ANSWER_MS;
    return input.now - input.pingSentAt >= answerLimit ? 'terminate' : 'none';
  }
  return input.now - input.lastInboundAt >= Math.min(idleLimit, announcedLimit) ? 'ping' : 'none';
}
