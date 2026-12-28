/**
 * 版の分け方（Git 版 / Store 版）。ビルド時の LINKFLOW_EDITION で決まる。
 * - git（既定）: β版機能（ADB・scrcpy・シームレスカーソル）を含む今までの版
 * - store: 公開版。β版機能は出さず、動かさない。GitHub Pages のページで配る（Microsoft Store 用の MSIX も作れる）
 * main / renderer のどちらからも読める純粋な定義だけを置く（fs などは使わない）。
 */

export type LinkFlowEdition = 'git' | 'store';

export const DEFAULT_EDITION: LinkFlowEdition = 'git';

/** 文字列を版へ正規化する（'store' 以外はすべて git 扱い） */
export function normalizeEdition(value: unknown): LinkFlowEdition {
  if (typeof value === 'string' && value.trim().toLowerCase() === 'store') {
    return 'store';
  }
  return DEFAULT_EDITION;
}

/** 版ごとの機能の有無 */
export interface EditionFeatures {
  /** β版機能（ADB・scrcpy・シームレスカーソル・APK の自動インストール）を出す・動かす */
  betaFeatures: boolean;
  /** 「スマホ操作」タブ（PhoneMirrorPanel）を出す */
  phoneControlTab: boolean;
  /** 「スマホを鳴らして探す」を「送信」タブに置く（スマホ操作タブが無い版） */
  findPhoneInTransferTab: boolean;
  /**
   * アプリが自分で更新する機能を持つ。実際に動くのは、インストーラーで入れたときだけ
   * （updater.ts の canSelfUpdate。Microsoft Store 用の MSIX では動かない）
   */
  selfUpdate: boolean;
}

export function getEditionFeatures(edition: LinkFlowEdition): EditionFeatures {
  if (edition === 'store') {
    return { betaFeatures: false, phoneControlTab: false, findPhoneInTransferTab: true, selfUpdate: true };
  }
  return { betaFeatures: true, phoneControlTab: true, findPhoneInTransferTab: false, selfUpdate: true };
}

/** ビルド成果物の出力先（Git 版の dist / dist-electron を上書きしないよう Store 版は別フォルダ） */
export function getBuildOutputDirs(edition: LinkFlowEdition): { renderer: string; electron: string } {
  return edition === 'store'
    ? { renderer: 'dist-store', electron: 'dist-electron-store' }
    : { renderer: 'dist', electron: 'dist-electron' };
}

/** main.js のあるフォルダ名から、対応するレンダラー出力フォルダ名を返す */
export function resolveRendererDirName(electronDirName: string): string {
  return electronDirName === getBuildOutputDirs('store').electron
    ? getBuildOutputDirs('store').renderer
    : getBuildOutputDirs('git').renderer;
}
