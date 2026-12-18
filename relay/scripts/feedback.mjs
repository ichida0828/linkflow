#!/usr/bin/env node
// 届いたご意見を読むコマンド（手元の Node から実行する。wrangler のログインが必要）
//   node scripts/feedback.mjs list [--limit 20] [--since YYYY-MM-DD] [--local]
//   node scripts/feedback.mjs show <番号> [--local]
// ご意見は D1（linkflow-codes）の feedback 表にある。IP アドレスや端末 ID は保存していない。
import { spawnSync } from 'node:child_process';

const DB_NAME = 'linkflow-codes';

function parseArgs(argv) {
  const opts = { local: false, limit: 20, positional: [] };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === '--local') opts.local = true;
    else if (a === '--limit') opts.limit = Number(argv[++i]);
    else if (a === '--since') opts.since = argv[++i];
    else opts.positional.push(a);
  }
  return opts;
}

/** --since の日付（UTC のその日の始まり）をミリ秒にする。不正なら null */
export function sinceToMillis(value) {
  if (typeof value !== 'string' || !/^\d{4}-\d{2}-\d{2}$/.test(value)) return null;
  const ms = Date.parse(`${value}T00:00:00Z`);
  return Number.isFinite(ms) ? ms : null;
}

/** 一覧用の SQL を作る（数値だけを埋め込むので文字列のエスケープは要らない） */
export function buildListSql({ limit = 20, sinceMs = null } = {}) {
  const n = Number.isInteger(limit) && limit > 0 && limit <= 500 ? limit : 20;
  const where = Number.isFinite(sinceMs) ? ` WHERE created_at >= ${Math.floor(sinceMs)}` : '';
  return (
    "SELECT id, datetime(created_at / 1000, 'unixepoch', '+9 hours') AS jst, platform, " +
    "app_version, edition, transport, CASE WHEN contact IS NULL THEN '' ELSE 'あり' END AS contact, " +
    `substr(replace(message, char(10), ' '), 1, 60) AS message FROM feedback${where} ORDER BY id DESC LIMIT ${n}`
  );
}

export function buildShowSql(id) {
  const n = Number(id);
  if (!Number.isInteger(n) || n <= 0) return null;
  return (
    "SELECT id, datetime(created_at / 1000, 'unixepoch', '+9 hours') AS jst, platform, message, contact, " +
    `app_version, edition, device, os, transport FROM feedback WHERE id = ${n}`
  );
}

function runSql(sql, local) {
  const args = ['wrangler', 'd1', 'execute', DB_NAME, local ? '--local' : '--remote', '--command', sql];
  // Windows の npx は .cmd のため shell 経由で呼ぶ（SQL にシングルクォートが入るので引数を自前で包む）
  const quoted = args.map((a) => (/[\s'"]/.test(a) ? `"${a.replace(/"/g, '\\"')}"` : a));
  const r = spawnSync('npx', quoted, { stdio: 'inherit', shell: true });
  if (r.status !== 0) {
    console.error('wrangler の実行に失敗しました。');
    process.exit(r.status ?? 1);
  }
}

function main() {
  const [cmd, ...rest] = process.argv.slice(2);
  const opts = parseArgs(rest);
  if (cmd === 'list') {
    const sinceMs = opts.since === undefined ? null : sinceToMillis(opts.since);
    if (opts.since !== undefined && sinceMs === null) {
      console.error('--since は YYYY-MM-DD の形で指定してください。');
      process.exit(1);
    }
    runSql(buildListSql({ limit: opts.limit, sinceMs }), opts.local);
  } else if (cmd === 'show') {
    const sql = buildShowSql(opts.positional[0]);
    if (!sql) {
      console.error('番号を指定してください（例: node scripts/feedback.mjs show 3）。');
      process.exit(1);
    }
    runSql(sql, opts.local);
  } else {
    console.log('使い方: node scripts/feedback.mjs list [--limit 20] [--since YYYY-MM-DD] [--local]');
    console.log('        node scripts/feedback.mjs show <番号> [--local]');
    process.exit(cmd ? 1 : 0);
  }
}

if (process.argv[1]?.endsWith('feedback.mjs')) main();
