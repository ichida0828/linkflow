// ビルド用スクリプト: node scripts/build.mjs [git|store]
// - git（既定）: dist / dist-electron に出力（今までの npm run build と同じ）
// - store: dist-store / dist-electron-store に出力（Git 版の出力を上書きしない）
// どちらも main.js のあるフォルダへ edition.json を書き、実行時に版を判別できるようにする。
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const rootDir = path.resolve(__dirname, '..');

const edition = process.argv[2] === 'store' ? 'store' : 'git';
const rendererOut = edition === 'store' ? 'dist-store' : 'dist';
const electronOut = edition === 'store' ? 'dist-electron-store' : 'dist-electron';

function run(label, args) {
  console.log(`[build:${edition}] ${label}`);
  const res = spawnSync(process.execPath, args, {
    cwd: rootDir,
    stdio: 'inherit',
    env: { ...process.env, LINKFLOW_EDITION: edition }
  });
  if (res.status !== 0) {
    console.error(`[build:${edition}] ${label} が失敗しました（終了コード ${res.status}）`);
    process.exit(res.status ?? 1);
  }
}

run('画面（vite build）', [
  path.join('node_modules', 'vite', 'bin', 'vite.js'),
  'build',
  '--outDir',
  rendererOut
]);
run('本体（tsc）', [
  path.join('node_modules', 'typescript', 'bin', 'tsc'),
  '-p',
  'tsconfig.electron.json',
  '--outDir',
  electronOut
]);

fs.mkdirSync(path.join(rootDir, electronOut), { recursive: true });
fs.writeFileSync(
  path.join(rootDir, electronOut, 'edition.json'),
  JSON.stringify({ edition }) + '\n',
  'utf8'
);
console.log(`[build:${edition}] 完了: ${rendererOut}/ ${electronOut}/`);
