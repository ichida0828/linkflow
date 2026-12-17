#!/usr/bin/env node
// 無料コードの管理コマンド（手元の Node から実行する）
//   node scripts/codes.mjs issue [--expires YYYY-MM-DD] [--note メモ] [--local]
//   node scripts/codes.mjs revoke <コード> [--local]
//   node scripts/codes.mjs list [--local]
// コードそのものは保存せず、SHA-256 だけを D1（linkflow-codes）に置く。
import { createHash, randomBytes } from 'node:crypto';
import { spawnSync } from 'node:child_process';

const DB_NAME = 'linkflow-codes';
const ALPHABET = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ234567';

/** コードを大文字・ハイフン／空白除去で正規化する（中継サーバーと同じ規則） */
export function normalizeCode(raw) {
  return String(raw).toUpperCase().replace(/[-\s]/g, '');
}

export function hashCode(raw) {
  return createHash('sha256').update(normalizeCode(raw)).digest('hex');
}

/** ランダムな 16 文字 base32 を XXXX-XXXX-XXXX-XXXX の形で返す */
export function generateCode() {
  const bytes = randomBytes(16);
  let s = '';
  for (let i = 0; i < 16; i++) s += ALPHABET[bytes[i] % 32]; // 256 % 32 == 0 なので偏らない
  return s.match(/.{4}/g).join('-');
}

/** SQL の文字列リテラル用に ' を二重にする */
function q(value) {
  return `'${String(value).replace(/'/g, "''")}'`;
}

function parseArgs(argv) {
  const opts = { local: false, positional: [] };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === '--local') opts.local = true;
    else if (a === '--expires') opts.expires = argv[++i];
    else if (a === '--note') opts.note = argv[++i];
    else opts.positional.push(a);
  }
  return opts;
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
  if (cmd === 'issue') {
    let expiresAt = 'NULL';
    if (opts.expires) {
      if (!/^\d{4}-\d{2}-\d{2}$/.test(opts.expires)) {
        console.error('--expires は YYYY-MM-DD で指定してください。');
        process.exit(2);
      }
      // その日の終わり（UTC）まで有効
      const ms = Date.parse(`${opts.expires}T23:59:59.999Z`);
      if (!Number.isFinite(ms)) {
        console.error('--expires の日付が正しくありません。');
        process.exit(2);
      }
      expiresAt = String(ms);
    }
    const code = generateCode();
    const note = opts.note ? q(opts.note) : 'NULL';
    const sql =
      'INSERT INTO codes (code_hash, device_id, expires_at, revoked, created_at, note) VALUES ' +
      `(${q(hashCode(code))}, NULL, ${expiresAt}, 0, ${Date.now()}, ${note})`;
    runSql(sql, opts.local);
    console.log(`\n発行したコード（この画面にしか表示されません。控えてください）:\n  ${code}\n`);
  } else if (cmd === 'revoke') {
    const code = opts.positional[0];
    if (!code) {
      console.error('使い方: node scripts/codes.mjs revoke <コード>');
      process.exit(2);
    }
    runSql(`UPDATE codes SET revoked = 1 WHERE code_hash = ${q(hashCode(code))}`, opts.local);
  } else if (cmd === 'list') {
    // コードやデバイス ID の値は出さず、ハッシュ先頭・期限・結び付きの有無だけ
    runSql(
      'SELECT substr(code_hash, 1, 8) AS hash_head, expires_at, ' +
        "CASE WHEN device_id IS NULL THEN 'なし' ELSE 'あり' END AS bound, revoked, created_at, note " +
        'FROM codes ORDER BY created_at DESC',
      opts.local,
    );
  } else {
    console.error('使い方: node scripts/codes.mjs <issue|revoke|list> [...] [--local]');
    process.exit(2);
  }
}

// import されたとき（テスト）は実行しない
if (process.argv[1]?.endsWith('codes.mjs')) {
  main();
}
