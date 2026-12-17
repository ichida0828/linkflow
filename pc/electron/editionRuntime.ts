import fs from 'node:fs';
import path from 'node:path';
import {
  DEFAULT_EDITION,
  getEditionFeatures,
  normalizeEdition,
  type EditionFeatures,
  type LinkFlowEdition
} from './edition';

/** ビルド時に書き出す版ファイル名（main.js と同じフォルダ） */
export const EDITION_FILE_NAME = 'edition.json';

export interface ResolveEditionOptions {
  env?: NodeJS.ProcessEnv;
  /** main.js のあるフォルダ */
  baseDir?: string;
  readFile?: (filePath: string) => string | null;
}

function defaultReadFile(filePath: string): string | null {
  try {
    return fs.readFileSync(filePath, 'utf8');
  } catch {
    return null;
  }
}

/**
 * 版を決める。優先順: 環境変数 LINKFLOW_EDITION → ビルド時に書いた edition.json → git。
 */
export function resolveEdition(options: ResolveEditionOptions = {}): LinkFlowEdition {
  const env = options.env ?? process.env;
  const fromEnv = env.LINKFLOW_EDITION;
  if (typeof fromEnv === 'string' && fromEnv.trim()) {
    return normalizeEdition(fromEnv);
  }
  const baseDir = options.baseDir ?? __dirname;
  const raw = (options.readFile ?? defaultReadFile)(path.join(baseDir, EDITION_FILE_NAME));
  if (raw) {
    try {
      const parsed = JSON.parse(raw) as { edition?: unknown };
      return normalizeEdition(parsed.edition);
    } catch {
      // 壊れた版ファイルは既定にフォールバック
    }
  }
  return DEFAULT_EDITION;
}

let cachedEdition: LinkFlowEdition | null = null;

/** main プロセスで使う、版の取得（初回のみ解決してキャッシュ） */
export function getEdition(): LinkFlowEdition {
  if (!cachedEdition) {
    cachedEdition = resolveEdition();
  }
  return cachedEdition;
}

export function getFeatures(): EditionFeatures {
  return getEditionFeatures(getEdition());
}
