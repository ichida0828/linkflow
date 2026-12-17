import { getEditionFeatures, normalizeEdition, type LinkFlowEdition } from '../electron/edition';

/** この画面がどちらの版か（ビルド時に埋め込まれる。未定義なら Git 版） */
export const EDITION: LinkFlowEdition = normalizeEdition(
  typeof __LINKFLOW_EDITION__ !== 'undefined' ? __LINKFLOW_EDITION__ : 'git'
);

export const FEATURES = getEditionFeatures(EDITION);
