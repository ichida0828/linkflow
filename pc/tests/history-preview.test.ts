import { describe, expect, it } from 'vitest';
import {
  HISTORY_PREVIEW_COUNT,
  NOTIFICATION_PREVIEW_COUNT,
  phoneClipboardItems,
  visibleItems
} from '../src/ClipboardNotifyPanel';
import type { ClipboardHistoryItem } from '../electron/types';
import { formatCountdown } from '../src/ui/format';
import { receivedFiles } from '../src/ReceivePanel';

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

describe('受け取るページの表示', () => {
  const items = Array.from({ length: 12 }, (_, i) => i);

  it('通知はふだん 2 件だけ出し、残りは「+N」で広げる', () => {
    expect(NOTIFICATION_PREVIEW_COUNT).toBe(2);
    expect(visibleItems(items, false, NOTIFICATION_PREVIEW_COUNT)).toEqual([0, 1]);
    expect(visibleItems(items, true, NOTIFICATION_PREVIEW_COUNT)).toHaveLength(12);
  });

  it('スマホでコピーした文字だけを並べる（PC でコピーしたものは含めない）', () => {
    const base = { kind: 'text', byteLength: 1, ts: 1 } as const;
    const history = [
      { ...base, id: 'a', origin: 'phone', text: 'x' },
      { ...base, id: 'b', origin: 'pc', text: 'y' }
    ] as ClipboardHistoryItem[];
    expect(phoneClipboardItems(history).map((i) => i.id)).toEqual(['a']);
  });

  it('届いたファイルは受信に成功したものだけ、最新スキャンを先頭に（重複は除く）', () => {
    const rec = (id: string, over: Record<string, unknown>) => ({
      id,
      direction: 'receive',
      kind: 'file',
      name: `${id}.pdf`,
      status: 'success',
      savedPath: `C:\\x\\${id}.pdf`,
      timestamp: 1,
      ...over
    });
    const history = [
      rec('a', {}),
      rec('sent', { direction: 'send' }),
      rec('fail', { status: 'error' }),
      rec('url', { kind: 'url' }),
      rec('nopath', { savedPath: undefined }),
      rec('b', {})
    ] as never;
    expect(receivedFiles(history, null).map((f) => f.name)).toEqual(['a.pdf', 'b.pdf']);
    const scan = { requestId: 'r', fileName: 'scan.pdf', savedPath: 'C:\\x\\scan.pdf', receivedAt: 1 };
    expect(receivedFiles(history, scan).map((f) => f.name)).toEqual(['scan.pdf', 'a.pdf', 'b.pdf']);
    const dup = { ...scan, fileName: 'a.pdf', savedPath: 'C:\\x\\a.pdf' };
    expect(receivedFiles(history, dup).map((f) => f.name)).toEqual(['a.pdf', 'b.pdf']);
    expect(receivedFiles(history, null, 1)).toHaveLength(1);
  });

  it('QR の残り時間は m:ss（0 未満は 0:00）', () => {
    expect(formatCountdown(272_000)).toBe('4:32');
    expect(formatCountdown(300_000)).toBe('5:00');
    expect(formatCountdown(59_001)).toBe('1:00');
    expect(formatCountdown(5_000)).toBe('0:05');
    expect(formatCountdown(-10)).toBe('0:00');
  });
});
