import crypto from 'node:crypto';
import { describe, expect, it } from 'vitest';
import { buildPairProof, pairProofSignInput, parsePairKey, type PairProofResponse } from '../electron/pairProof';
import { encodePairingUri, decodePairingUri } from '../electron/protocol';
import { relayHkdf } from '../electron/relayCrypto';
import { computeCertFingerprintFromDer, generateSelfSignedCert } from '../electron/security';

const identity = generateSelfSignedCert('pc-1');
const response = { authToken: 'ab'.repeat(32), pcId: 'pc-1', pcName: 'PC' };

function phone() {
  const { publicKey, privateKey } = crypto.generateKeyPairSync('ec', { namedCurve: 'prime256v1' });
  const pairKey = publicKey.export({ format: 'der', type: 'spki' }).toString('base64');
  return { privateKey, pairKey, body: Buffer.from(JSON.stringify({ pairToken: 'x', pairKey })) };
}

function verify({ proof }: PairProofResponse, body: Buffer): boolean {
  const cert = new crypto.X509Certificate(Buffer.from(proof.cert, 'base64'));
  return crypto.verify(
    'sha256',
    pairProofSignInput(body, proof.payload),
    cert.publicKey,
    Buffer.from(proof.signature, 'base64')
  );
}

describe('中継でのペアリングの本人確認', () => {
  it('QR の証明書で署名し、authToken は要求したスマホだけが取り出せる', () => {
    const p = phone();
    const result = buildPairProof(p.body, parsePairKey(p.pairKey)!, response, identity);
    expect(computeCertFingerprintFromDer(Buffer.from(result.proof.cert, 'base64'))).toBe(identity.certFingerprint);
    expect(verify(result, p.body)).toBe(true);
    expect(JSON.stringify(result)).not.toContain(response.authToken);

    const payload = JSON.parse(result.proof.payload) as { key: string; sealedToken: string; pcId: string };
    expect(payload.pcId).toBe('pc-1');
    const open = (privateKey: crypto.KeyObject) => {
      const secret = crypto.diffieHellman({ privateKey, publicKey: parsePairKey(payload.key)! });
      const key = relayHkdf(secret, crypto.createHash('sha256').update(p.body).digest(), 'linkflow-pair-seal-v1');
      const sealed = Buffer.from(payload.sealedToken, 'base64');
      const d = crypto.createDecipheriv('aes-256-gcm', key, sealed.subarray(0, 12));
      d.setAuthTag(sealed.subarray(-16));
      return Buffer.concat([d.update(sealed.subarray(12, -16)), d.final()]).toString();
    };
    expect(open(p.privateKey)).toBe(response.authToken);
    expect(() => open(phone().privateKey)).toThrow();
  });

  it('別の要求への返事や、書き換えた中身では署名が合わない', () => {
    const p = phone();
    const result = buildPairProof(p.body, parsePairKey(p.pairKey)!, response, identity);
    expect(verify(result, phone().body)).toBe(false);
    result.proof.payload = result.proof.payload.replace('"PC"', '"XX"');
    expect(verify(result, p.body)).toBe(false);
  });

  it('P-256 以外の鍵や壊れた鍵は受け付けない', () => {
    const p384 = crypto.generateKeyPairSync('ec', { namedCurve: 'secp384r1' }).publicKey;
    expect(parsePairKey(p384.export({ format: 'der', type: 'spki' }).toString('base64'))).toBeNull();
    for (const bad of ['', 'xxx', 1, null, 'A'.repeat(600)]) expect(parsePairKey(bad)).toBeNull();
  });

  it('QR に対応の印が入り、読み取っても残る', () => {
    const qr = {
      v: 1 as const,
      pcId: 'pc-1',
      pcName: 'PC',
      hosts: ['192.168.1.2'],
      port: 51820,
      pairToken: 'a'.repeat(64),
      certFingerprint: identity.certFingerprint,
      relayUrl: 'https://relay.example.com',
      relayPair: true,
      pairProof: 1
    };
    expect(decodePairingUri(encodePairingUri(qr))).toEqual(qr);
  });
});
