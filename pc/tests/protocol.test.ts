import { describe, expect, it } from 'vitest';
import {
  decodePairingUri,
  encodePairingUri,
  isValidCertFingerprint,
  isValidHttpUrl,
  sanitizeFileName,
  type PairingQrPayload
} from '../electron/protocol';

describe('protocol: URL バリデーション・サニタイズ・ペアリング URI', () => {
  it('http:// と https:// のみ許可し危険なスキームや不正 URL を拒否する', () => {
    expect(isValidHttpUrl('https://example.com/path?a=1')).toBe(true);
    expect(isValidHttpUrl('http://192.168.1.10:8080/test')).toBe(true);

    expect(isValidHttpUrl('javascript:alert(1)')).toBe(false);
    expect(isValidHttpUrl('file:///C:/Windows/System32/cmd.exe')).toBe(false);
    expect(isValidHttpUrl('data:text/html,<script>alert(1)</script>')).toBe(false);
    expect(isValidHttpUrl('ftp://example.com/file.zip')).toBe(false);
    expect(isValidHttpUrl('intent://scan/#Intent;end')).toBe(false);
    expect(isValidHttpUrl('https://example.com/\nLocation: evil')).toBe(false);
    expect(isValidHttpUrl('')).toBe(false);
    expect(isValidHttpUrl('not-a-url')).toBe(false);
  });

  it('受信ファイル名からパストラバーサルや Windows 禁止文字を除去する', () => {
    expect(sanitizeFileName('../../Windows/system32/evil.exe')).toBe('evil.exe');
    expect(sanitizeFileName('..\\..\\secret.txt')).toBe('secret.txt');
    expect(sanitizeFileName('a<b>c:d"e/f\\g|h?i*j.jpg')).toBe('g_h_i_j.jpg');
    expect(sanitizeFileName('photo:01*?.png')).toBe('photo_01__.png');
    expect(sanitizeFileName('CON.txt')).toBe('_CON.txt');
    expect(sanitizeFileName('   ...   ')).toBe('file');
    expect(sanitizeFileName('日本語の写真 2026.jpg')).toBe('日本語の写真 2026.jpg');
  });

  it('linkflow://pair?data=<base64url> をパディングなしでエンコード・デコードできる（relayUrl 任意対応）', () => {
    const payload: PairingQrPayload = {
      v: 1,
      pcId: '11111111-2222-3333-4444-555555555555',
      pcName: 'MY-WINDOWS-PC',
      hosts: ['192.168.1.20'],
      port: 51820,
      pairToken: 'a'.repeat(64),
      certFingerprint: 'b'.repeat(64),
      relayUrl: 'https://linkflow-relay.example.workers.dev'
    };

    const uri = encodePairingUri(payload);
    expect(uri.startsWith('linkflow://pair?data=')).toBe(true);
    const encodedData = uri.slice('linkflow://pair?data='.length);
    expect(encodedData.includes('=')).toBe(false);

    const decoded = decodePairingUri(uri);
    expect(decoded).toEqual(payload);

    // relayUrl なしでも有効
    const { relayUrl: _omit, ...withoutRelay } = payload;
    expect(decodePairingUri(encodePairingUri(withoutRelay))).toEqual(withoutRelay);

    // 不正な relayUrl は拒否
    const invalidRelayPayload = { ...payload, relayUrl: 'javascript:alert(1)' };
    expect(() => decodePairingUri(encodePairingUri(invalidRelayPayload))).toThrow();
  });

  it('証明書フィンガープリントは小文字64桁 hex のみ有効とする', () => {
    expect(isValidCertFingerprint('0123456789abcdef'.repeat(4))).toBe(true);
    expect(isValidCertFingerprint('0123456789ABCDEF'.repeat(4))).toBe(false);
    expect(isValidCertFingerprint('aa:bb:cc')).toBe(false);
    expect(isValidCertFingerprint('a'.repeat(63))).toBe(false);
  });
});
