/**
 * Vitest (Node 環境) 上で Cloudflare Workers の DurableObject 基底クラスを
 * 単体テストするための最小限シム。本番 Worker では実行されない。
 */
export class DurableObject<Env = unknown> {
  protected ctx: unknown;
  protected env: Env;

  constructor(ctx: unknown, env: Env) {
    this.ctx = ctx;
    this.env = env;
  }
}
