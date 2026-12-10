import { describe, expect, it } from 'vitest';
import { alignToEdge } from '../electron/edgeDropWindow';

describe('alignToEdge', () => {
  it('右側で OS が幅を広げたときは、ウィンドウの右端を画面端にそろえる', () => {
    // 画面の右端 x=1920、10px の帯を頼んだが 32px になった場合
    expect(alignToEdge('right', { x: 1910, width: 10 }, 32)).toBe(1888);
  });

  it('右側で指定どおりの幅なら位置を変えない', () => {
    expect(alignToEdge('right', { x: 1910, width: 10 }, 10)).toBe(1910);
  });

  it('左側は左端に置くので位置を変えない', () => {
    expect(alignToEdge('left', { x: 0, width: 10 }, 32)).toBe(0);
  });
});
