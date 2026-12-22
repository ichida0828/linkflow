import { createElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it } from 'vitest';
import { TOAST_MS, ToastView, type ToastTone } from '../src/ui/Toast';

const render = (tone: ToastTone) =>
  renderToStaticMarkup(createElement(ToastView, { text: 'お知らせ', tone, onClose: () => undefined }));

// 成功のチェックマークの線（Icon.tsx の check）
const CHECK_PATH = 'M5 12l5 5L20 7';

describe('お知らせ（トースト）', () => {
  it('成功のときだけチェックマークを付ける', () => {
    expect(render('ok')).toContain(CHECK_PATH);
    for (const tone of ['info', 'warn', 'err'] as const) {
      expect(render(tone)).not.toContain(CHECK_PATH);
    }
  });

  it('失敗と注意は、すぐ読み上げられ、閉じるボタンがある', () => {
    for (const tone of ['warn', 'err'] as const) {
      expect(render(tone)).toContain('role="alert"');
      expect(render(tone)).toContain('お知らせを閉じる');
    }
    expect(render('ok')).toContain('role="status"');
  });

  it('失敗は成功より長く出す', () => {
    expect(TOAST_MS.err).toBeGreaterThan(TOAST_MS.ok);
  });
});
