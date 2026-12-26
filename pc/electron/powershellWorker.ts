import { spawn, type ChildProcessWithoutNullStreams } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

/** 常駐 PowerShell ワーカーのうち、呼び出し側が使う部分だけの型（テストで差し替えられるようにする） */
export interface WorkerProcessLike {
  killed?: boolean;
  stdin: {
    writable: boolean;
    write(chunk: string, encoding?: BufferEncoding): boolean;
    end(): void;
  };
  stdout: NodeJS.ReadableStream;
  stderr?: NodeJS.ReadableStream | null;
  kill(signal?: NodeJS.Signals | number): boolean;
  on(event: 'exit', listener: (code: number | null, signal: NodeJS.Signals | null) => void): this;
  on(event: 'error', listener: (err: Error) => void): this;
  once(event: 'exit', listener: (code: number | null, signal: NodeJS.Signals | null) => void): this;
}

/**
 * スクリプトを一時ファイルへ書き出して、常駐 PowerShell として起動する。
 * 一時ファイルは、ワーカーが終わったとき（起動に失敗したときも）に消す。
 */
export function spawnPowerShellScript(name: string, script: string): WorkerProcessLike {
  const scriptPath = path.join(os.tmpdir(), `linkflow-${name}-${process.pid}-${Date.now()}.ps1`);
  // Windows PowerShell 5.1 で UTF-8 として確実に解釈されるよう BOM 付きで書き出す
  fs.writeFileSync(scriptPath, `\uFEFF${script}`, 'utf8');

  const cleanupScriptFile = () => {
    try {
      if (fs.existsSync(scriptPath)) {
        fs.unlinkSync(scriptPath);
      }
    } catch {
      // ignore cleanup failure
    }
  };

  const child = spawn(
    'powershell.exe',
    ['-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-File', scriptPath],
    {
      windowsHide: true,
      stdio: ['pipe', 'pipe', 'pipe']
    }
  ) as unknown as ChildProcessWithoutNullStreams;

  child.once('exit', cleanupScriptFile);
  child.once('error', cleanupScriptFile);

  return child;
}
