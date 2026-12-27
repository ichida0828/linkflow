import { describe, expect, it } from 'vitest';
import { PRESENTATION_QUIET_TTL_MS, PresentationQuiet } from '../electron/presentationQuiet';

describe('発表モード中の通知停止', () => {
  it('発表中だけ止め、終わりの知らせで戻す', () => {
    const quiet = new PresentationQuiet(() => 0);
    expect(quiet.isQuiet()).toBe(false);
    quiet.update('device-1', true);
    expect(quiet.isQuiet()).toBe(true);
    quiet.update('device-1', false);
    expect(quiet.isQuiet()).toBe(false);
  });

  it('終わりの知らせが届かなくても、期限が過ぎれば戻る。再送で延びる', () => {
    let now = 0;
    const quiet = new PresentationQuiet(() => now);
    quiet.update('device-1', true);
    now = PRESENTATION_QUIET_TTL_MS - 1;
    expect(quiet.isQuiet()).toBe(true);
    quiet.update('device-1', true);
    now += PRESENTATION_QUIET_TTL_MS - 1;
    expect(quiet.isQuiet()).toBe(true);
    now += 1;
    expect(quiet.isQuiet()).toBe(false);
  });

  it('1 台が終わっても、もう 1 台が発表中なら止めたまま', () => {
    const quiet = new PresentationQuiet(() => 0);
    quiet.update('device-1', true);
    quiet.update('device-2', true);
    quiet.update('device-1', false);
    expect(quiet.isQuiet()).toBe(true);
  });
});
