import { describe, expect, it } from 'vitest';
import { isRunnableFile } from '../electron/runnableFile';

describe('isRunnableFile', () => {
  it('実行できる形式は true（大文字も）', () => {
    expect(isRunnableFile('C:\\Downloads\\setup.exe')).toBe(true);
    expect(isRunnableFile('C:\\Downloads\\RUN.BAT')).toBe(true);
    expect(isRunnableFile('C:\\Downloads\\a.ps1')).toBe(true);
    expect(isRunnableFile('C:\\Downloads\\link.lnk')).toBe(true);
  });

  it('書類・画像・APK は false', () => {
    expect(isRunnableFile('C:\\Downloads\\議事録.pdf')).toBe(false);
    expect(isRunnableFile('C:\\Downloads\\IMG_0001.JPG')).toBe(false);
    expect(isRunnableFile('C:\\Downloads\\app-release.apk')).toBe(false);
    expect(isRunnableFile('C:\\Downloads\\no-extension')).toBe(false);
  });
});
