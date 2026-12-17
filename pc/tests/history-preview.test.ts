import { describe, expect, it } from 'vitest';
import { HISTORY_PREVIEW_COUNT, visibleItems } from '../src/ClipboardNotifyPanel';

describe('通知・クリップボード履歴の表示件数', () => {
  const items = Array.from({ length: 12 }, (_, i) => i);

  it('広げていなければ新しいものから 5 件だけ', () => {
    expect(HISTORY_PREVIEW_COUNT).toBe(5);
    expect(visibleItems(items, false)).toEqual([0, 1, 2, 3, 4]);
  });

  it('広げると全件', () => {
    expect(visibleItems(items, true)).toHaveLength(12);
  });

  it('5 件以下ならそのまま', () => {
    expect(visibleItems([1, 2], false)).toEqual([1, 2]);
  });
});
