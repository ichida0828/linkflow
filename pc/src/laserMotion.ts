/**
 * 発表モードの点の動きの計算（画面に依存しない純粋な処理だけを置く）。
 * 位置は画面に対する 0〜1 の割合、時刻は ms。
 */

export interface LaserPoint {
  x: number;
  y: number;
}

/** 届いた位置へ近づく速さ（時定数）。大きいほど滑らかだが遅れる。一定の速さで動かしたときの遅れがほぼこの時間になる */
export const SMOOTHING_TAU_MS = 22;
/** 残像の長さ（時間）と、尾を作る点の数 */
export const TRAIL_MS = 120;
export const TRAIL_POINTS = 16;

/** 前の描画から dtMs たったときの点の位置。描画の間隔（60Hz・144Hz など）が違っても同じ動きになる */
export function smoothToward(current: LaserPoint, target: LaserPoint, dtMs: number): LaserPoint {
  const k = 1 - Math.exp(-Math.max(0, dtMs) / SMOOTHING_TAU_MS);
  return {
    x: current.x + (target.x - current.x) * k,
    y: current.y + (target.y - current.y) * k
  };
}

/** 描いた位置を時刻つきで覚え、残像の尾の形（先頭＝点、末尾＝いちばん古い位置）を返す */
export class LaserTrail {
  private history: Array<LaserPoint & { t: number }> = [];

  clear(): void {
    this.history = [];
  }

  push(point: LaserPoint, t: number): void {
    this.history.push({ x: point.x, y: point.y, t });
    // 尾の端をなめらかに補間するため、範囲の外の点も 2 つ残す
    while (this.history.length > 3 && this.history[2].t < t - TRAIL_MS) this.history.shift();
  }

  points(now: number): LaserPoint[] {
    if (this.history.length === 0) return [];
    return Array.from({ length: TRAIL_POINTS }, (_, i) =>
      this.at(now - (TRAIL_MS * i) / (TRAIL_POINTS - 1))
    );
  }

  /** 時刻 t の位置。描画の合間は Catmull-Rom 曲線でつなぐ（速く回したときに尾が角張らないように） */
  private at(t: number): LaserPoint {
    const h = this.history;
    const last = h[h.length - 1];
    if (t >= last.t) return { x: last.x, y: last.y };
    if (t <= h[0].t) return { x: h[0].x, y: h[0].y };
    let i = h.length - 2;
    while (h[i].t > t) i--;
    const p1 = h[i];
    const p2 = h[i + 1];
    const p0 = h[i - 1] ?? p1;
    const p3 = h[i + 2] ?? p2;
    const u = (t - p1.t) / (p2.t - p1.t);
    const curve = (a: number, b: number, c: number, d: number) =>
      0.5 * (2 * b + (c - a) * u + (2 * a - 5 * b + 4 * c - d) * u * u + (3 * b - a - 3 * c + d) * u * u * u);
    return { x: curve(p0.x, p1.x, p2.x, p3.x), y: curve(p0.y, p1.y, p2.y, p3.y) };
  }
}
