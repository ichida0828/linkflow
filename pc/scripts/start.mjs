import { execFileSync, spawn } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const rootDir = path.resolve(__dirname, '..');
const prepareOnly = process.argv.includes('--prepare-only');

function ensureWindowsBrandedExe() {
  const electronDistDir = path.join(rootDir, 'node_modules', 'electron', 'dist');
  const electronExe = path.join(electronDistDir, 'electron.exe');
  const linkflowExe = path.join(electronDistDir, 'LinkFlow.exe');
  const icoPath = path.join(rootDir, 'assets', 'icon.ico');
  const patchScript = path.join(__dirname, 'patch-exe-icon.ps1');

  if (!fs.existsSync(electronExe)) {
    throw new Error(`electron.exe が見つかりません: ${electronExe}`);
  }
  if (!fs.existsSync(icoPath) || !fs.existsSync(patchScript)) {
    return electronExe;
  }

  let needsRebuild = !fs.existsSync(linkflowExe);
  if (!needsRebuild) {
    const exeStat = fs.statSync(linkflowExe);
    const srcExeStat = fs.statSync(electronExe);
    const icoStat = fs.statSync(icoPath);
    // 書き換えの内容（アイコン・ファイルの説明）が変わったときも作り直す
    const patchStat = fs.statSync(patchScript);
    if (
      exeStat.mtimeMs < srcExeStat.mtimeMs ||
      exeStat.mtimeMs < icoStat.mtimeMs ||
      exeStat.mtimeMs < patchStat.mtimeMs
    ) {
      needsRebuild = true;
    }
  }

  if (!needsRebuild) {
    return linkflowExe;
  }

  // EndUpdateResource がプロジェクト配下で失敗する環境を避けるため、OS の一時フォルダでアイコンを書き換えてから配置する
  const tmpExe = path.join(os.tmpdir(), `linkflow-patch-${process.pid}.exe`);
  const stagedExe = path.join(electronDistDir, `LinkFlow.stage.${process.pid}.exe`);
  try {
    fs.copyFileSync(electronExe, tmpExe);
    execFileSync(
      'powershell.exe',
      [
        '-NoProfile',
        '-ExecutionPolicy',
        'Bypass',
        '-File',
        patchScript,
        '-ExePath',
        tmpExe,
        '-IcoPath',
        icoPath
      ],
      { stdio: 'inherit' }
    );
    fs.copyFileSync(tmpExe, stagedExe);
    fs.renameSync(stagedExe, linkflowExe);
    return linkflowExe;
  } catch (err) {
    for (const p of [tmpExe, stagedExe]) {
      if (fs.existsSync(p)) {
        try {
          fs.unlinkSync(p);
        } catch {
          // 一時ファイル削除失敗は無視
        }
      }
    }
    if (fs.existsSync(linkflowExe)) {
      console.warn(
        '[start] LinkFlow.exe のアイコン更新に失敗したため既存ファイルを使用します:',
        err instanceof Error ? err.message : String(err)
      );
      return linkflowExe;
    }
    console.warn(
      '[start] LinkFlow.exe の作成に失敗したため electron.exe にフォールバックします:',
      err instanceof Error ? err.message : String(err)
    );
    return electronExe;
  } finally {
    if (fs.existsSync(tmpExe)) {
      try {
        fs.unlinkSync(tmpExe);
      } catch {
        // 一時ファイル削除失敗は無視
      }
    }
  }
}

function main() {
  if (process.platform === 'win32') {
    const targetExe = ensureWindowsBrandedExe();
    if (prepareOnly) {
      console.log('[start] 準備完了:', targetExe);
      return;
    }
    const child = spawn(targetExe, ['.'], {
      cwd: rootDir,
      stdio: 'inherit'
    });
    child.on('exit', (code) => {
      process.exit(code ?? 0);
    });
    return;
  }

  if (prepareOnly) {
    console.log('[start] 非 Windows 環境のためランチャー生成は不要です');
    return;
  }

  const child = spawn('npx', ['electron', '.'], {
    cwd: rootDir,
    stdio: 'inherit'
  });
  child.on('exit', (code) => {
    process.exit(code ?? 0);
  });
}

main();
