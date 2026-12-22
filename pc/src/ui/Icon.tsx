import React from 'react';

/** アイコン名。SVG パスはモック（Main.dc.html）から写したもの。 */
export type IconName =
  | 'send'
  | 'photos'
  | 'clip'
  | 'phone'
  | 'gear'
  | 'back'
  | 'reload'
  | 'privacy'
  | 'device'
  | 'sendPhone'
  | 'doc'
  | 'contrast'
  | 'camera'
  | 'up'
  | 'down'
  | 'link'
  | 'folder'
  | 'copy'
  | 'x'
  | 'bell'
  | 'cursor'
  | 'wifi'
  | 'power'
  | 'edge'
  | 'key'
  | 'start'
  | 'pulse'
  | 'metered'
  | 'apk'
  | 'chevron'
  | 'check'
  | 'alert'
  | 'recv'
  | 'touch'
  | 'trash'
  | 'swap'
  | 'plus'
  | 'cloud'
  | 'external'
  | 'chevronDown';

const PATHS: Record<IconName, string[]> = {
  send: ['M3 15v4a2 2 0 0 0 2 2h14a2 2 0 0 0 2-2v-4', 'M12 3v12', 'M7 8l5-5 5 5'],
  photos: [
    'M5 3h14a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2z',
    'M21 15l-5-5L5 21',
    'M8.5 10a1.5 1.5 0 1 0 0-3 1.5 1.5 0 0 0 0 3z'
  ],
  clip: [
    'M9 2h6a1 1 0 0 1 1 1v2a1 1 0 0 1-1 1H9a1 1 0 0 1-1-1V3a1 1 0 0 1 1-1z',
    'M16 4h2a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2h2',
    'M9 13h6M9 17h4'
  ],
  phone: ['M10 2h7a2 2 0 0 1 2 2v16a2 2 0 0 1-2 2h-7', 'M3 12h10', 'M10 9l3 3-3 3'],
  gear: [
    'M12 15a3 3 0 1 0 0-6 3 3 0 0 0 0 6z',
    'M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 1 1-4 0v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06A1.65 1.65 0 0 0 4.68 15a1.65 1.65 0 0 0-1.51-1H3a2 2 0 1 1 0-4h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06A1.65 1.65 0 0 0 9 4.68a1.65 1.65 0 0 0 1-1.51V3a2 2 0 1 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06A1.65 1.65 0 0 0 19.4 9a1.65 1.65 0 0 0 1.51 1H21a2 2 0 1 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1z'
  ],
  back: ['M15 18l-6-6 6-6'],
  reload: ['M21 12a9 9 0 1 1-2.6-6.4', 'M21 3v6h-6'],
  privacy: [
    'M3 3l18 18',
    'M10.6 5.1A10 10 0 0 1 12 5c6 0 10 7 10 7a17 17 0 0 1-3.2 3.9',
    'M6.6 6.6A17 17 0 0 0 2 12s4 7 10 7a9.7 9.7 0 0 0 5.4-1.6'
  ],
  device: ['M7 2h10a2 2 0 0 1 2 2v16a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2z', 'M11 18h2'],
  sendPhone: [
    'M7 2h10a2 2 0 0 1 2 2v16a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2z',
    'M12 15V7',
    'M8.5 10.5L12 7l3.5 3.5'
  ],
  doc: ['M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z', 'M14 2v6h6', 'M8 13h8M8 17h5'],
  contrast: ['M12 3a9 9 0 1 0 0 18z', 'M12 3a9 9 0 0 1 0 18'],
  camera: [
    'M4 8h3l2-3h6l2 3h3a1 1 0 0 1 1 1v10a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1V9a1 1 0 0 1 1-1z',
    'M12 16.5a3.5 3.5 0 1 0 0-7 3.5 3.5 0 0 0 0 7z'
  ],
  up: ['M12 19V5', 'M6 11l6-6 6 6'],
  down: ['M12 5v14', 'M6 13l6 6 6-6'],
  link: [
    'M10 13a5 5 0 0 0 7.5.5l3-3a5 5 0 0 0-7-7l-1.7 1.7',
    'M14 11a5 5 0 0 0-7.5-.5l-3 3a5 5 0 0 0 7 7l1.7-1.7'
  ],
  folder: ['M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z'],
  copy: [
    'M11 9h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2h-8a2 2 0 0 1-2-2v-8a2 2 0 0 1 2-2z',
    'M5 15H4a1 1 0 0 1-1-1V4a1 1 0 0 1 1-1h10a1 1 0 0 1 1 1v1'
  ],
  x: ['M6 6l12 12M18 6L6 18'],
  bell: ['M6 8a6 6 0 0 1 12 0c0 7 3 9 3 9H3s3-2 3-9', 'M10.3 21a1.9 1.9 0 0 0 3.4 0'],
  cursor: ['M4 3l7 17 2.5-7.5L21 10z'],
  wifi: ['M12 20h.01', 'M8.5 16.5a5 5 0 0 1 7 0', 'M5 13a10 10 0 0 1 14 0', 'M2 9.5a15 15 0 0 1 20 0'],
  power: ['M12 2v10', 'M18.4 6.6a9 9 0 1 1-12.8 0'],
  edge: ['M5 3h14a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2z', 'M16 3v18'],
  key: [
    'M4 6h16a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2z',
    'M7 10h.01M11 10h.01M15 10h.01',
    'M7 14h10'
  ],
  start: ['M4 4h16v12H4z', 'M8 20h8', 'M12 16v4'],
  pulse: ['M3 12h4l3-8 4 16 3-8h4'],
  metered: ['M4 20v-4', 'M9 20v-8', 'M14 20V8', 'M19 20V4'],
  apk: [
    'M7 2h10a2 2 0 0 1 2 2v16a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2z',
    'M12 7v7',
    'M9 11l3 3 3-3'
  ],
  chevron: ['M9 6l6 6-6 6'],
  check: ['M5 12l5 5L20 7'],
  recv: ['M3 15v4a2 2 0 0 0 2 2h14a2 2 0 0 0 2-2v-4', 'M12 3v12', 'M7 10l5 5 5-5'],
  touch: [
    'M9 12V5a2 2 0 1 1 4 0v6',
    'M13 11a2 2 0 0 1 4 0v1a2 2 0 0 1 3 1.7V16a6 6 0 0 1-6 6h-1.5a6 6 0 0 1-4.7-2.3L4.5 15a1.8 1.8 0 0 1 2.7-2.3L9 14.5'
  ],
  trash: ['M4 7h16', 'M10 11v6', 'M14 11v6', 'M6 7l1 13h10l1-13', 'M9 7V4h6v3'],
  swap: ['M7 7h13', 'M16 3l4 4-4 4', 'M17 17H4', 'M8 13l-4 4 4 4'],
  plus: ['M12 5v14', 'M5 12h14'],
  cloud: ['M7 18h10a4 4 0 0 0 .5-7.97A6 6 0 0 0 6.1 9.1 4.5 4.5 0 0 0 7 18z'],
  external: ['M14 4h6v6', 'M20 4l-9 9', 'M18 14v5a1 1 0 0 1-1 1H5a1 1 0 0 1-1-1V7a1 1 0 0 1 1-1h5'],
  chevronDown: ['M6 9l6 6 6-6'],
  alert: ['M12 9v4', 'M12 17h.01', 'M10.3 3.9L1.8 18a2 2 0 0 0 1.7 3h17a2 2 0 0 0 1.7-3L13.7 3.9a2 2 0 0 0-3.4 0z']
};

interface IconProps {
  name: IconName;
  size?: number;
  strokeWidth?: number;
  /** 線の色を指定したいときだけ（既定は currentColor） */
  color?: string;
}

/** 線画アイコン。装飾なので読み上げ対象から外す。 */
export const Icon: React.FC<IconProps> = ({ name, size = 18, strokeWidth = 2, color }) => (
  <svg
    width={size}
    height={size}
    viewBox="0 0 24 24"
    fill="none"
    stroke={color ?? 'currentColor'}
    strokeWidth={strokeWidth}
    strokeLinecap="round"
    strokeLinejoin="round"
    aria-hidden="true"
    focusable="false"
  >
    {PATHS[name].map((d) => (
      <path key={d} d={d} />
    ))}
  </svg>
);

/** 電池アイコン（残量の塗りつぶし入り） */
export const BatteryIcon: React.FC<{ size?: number }> = ({ size = 18 }) => (
  <svg
    width={size}
    height={size}
    viewBox="0 0 24 24"
    fill="none"
    stroke="currentColor"
    strokeWidth={1.8}
    strokeLinecap="round"
    strokeLinejoin="round"
    aria-hidden="true"
    focusable="false"
  >
    <path d="M3 8h15v8H3z" />
    <path d="M21 11v2" />
    <path d="M5.5 10.5h8v3h-8z" />
  </svg>
);
