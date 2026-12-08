/**
 * 写真サムネイル取得用の小さなユーティリティ（LRU キャッシュと並列数制限）。
 * Electron に依存しない純粋なロジックなので単体テストできる。
 */

/** 挿入順 Map を使った簡易 LRU キャッシュ */
export class LruCache<V> {
  private readonly map = new Map<string, V>();

  constructor(private readonly maxEntries: number) {}

  get(key: string): V | undefined {
    const value = this.map.get(key);
    if (value === undefined) return undefined;
    // 参照されたものを最新側へ移す
    this.map.delete(key);
    this.map.set(key, value);
    return value;
  }

  set(key: string, value: V): void {
    this.map.delete(key);
    this.map.set(key, value);
    while (this.map.size > this.maxEntries) {
      const oldest = this.map.keys().next().value as string;
      this.map.delete(oldest);
    }
  }

  clear(): void {
    this.map.clear();
  }

  get size(): number {
    return this.map.size;
  }
}

/**
 * items を最大 limit 並列で処理し、入力と同じ順序で結果を返す。
 * worker は例外を投げない前提（投げた場合は全体が reject される）。
 */
export async function mapWithConcurrency<T, R>(
  items: readonly T[],
  limit: number,
  worker: (item: T, index: number) => Promise<R>
): Promise<R[]> {
  const results = new Array<R>(items.length);
  let next = 0;
  const runners = Array.from({ length: Math.max(1, Math.min(limit, items.length)) }, async () => {
    while (next < items.length) {
      const i = next++;
      results[i] = await worker(items[i], i);
    }
  });
  await Promise.all(runners);
  return results;
}

/**
 * 新着 1 枚を写真トレイ一覧の先頭へ重複なく差し込み、上限件数に収める。
 */
export function mergeAddedPhoto<T extends { id: string }>(
  prev: readonly T[],
  added: T,
  maxItems = 24
): T[] {
  const limit = Math.max(1, Math.floor(maxItems));
  return [added, ...prev.filter((item) => item.id !== added.id)].slice(0, limit);
}
