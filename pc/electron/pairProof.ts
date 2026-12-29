import crypto from 'node:crypto';
import type { PairResponse } from './protocol';
import { relayHkdf } from './relayCrypto';

/**
 * 中継でのペアリングの「PC の本人確認」。
 * 直接のペアリングでは TLS の証明書で PC を確かめられるが、中継では TLS が PC の手前で終わる。
 * そこで PC が、QR に載せた証明書の秘密鍵で、スマホの要求と自分の返事に署名する。
 * authToken は使い捨ての鍵どうし（P-256 の ECDH）で作った鍵で包むので、QR を見た人が中継の通信を読んでも取り出せない。
 */
export const PAIR_PROOF_VERSION = 1;
const SIGN_CONTEXT = 'linkflow-pair-proof-v1';
const SEAL_INFO = 'linkflow-pair-seal-v1';
const IV_BYTES = 12;

export interface PairProofResponse {
  proof: {
    /** 署名の対象。JSON の文字列のまま送り、受け取った側は確かめてから読む */
    payload: string;
    /** PC の証明書（DER の base64）。QR の certFingerprint と一致しなければならない */
    cert: string;
    /** RSA（PKCS#1 v1.5・SHA-256）の署名（base64） */
    signature: string;
  };
}

/** スマホの使い捨て公開鍵（SPKI の base64）を読む。P-256 でなければ null */
export function parsePairKey(value: unknown): crypto.KeyObject | null {
  if (typeof value !== 'string' || value.length > 512) return null;
  try {
    const key = crypto.createPublicKey({ key: Buffer.from(value, 'base64'), format: 'der', type: 'spki' });
    return key.asymmetricKeyType === 'ec' && key.asymmetricKeyDetails?.namedCurve === 'prime256v1' ? key : null;
  } catch {
    return null;
  }
}

/** 署名する中身。要求の本文を含めるので、途中で差し替えられた要求への返事はスマホ側で拒否される */
export function pairProofSignInput(requestBody: Buffer, payload: string): Buffer {
  const requestHash = crypto.createHash('sha256').update(requestBody).digest('hex');
  return Buffer.from(`${SIGN_CONTEXT}\n${requestHash}\n${payload}`, 'utf8');
}

export function buildPairProof(
  requestBody: Buffer,
  phoneKey: crypto.KeyObject,
  response: PairResponse,
  identity: { certPem: string; keyPem: string }
): PairProofResponse {
  const { publicKey, privateKey } = crypto.generateKeyPairSync('ec', { namedCurve: 'prime256v1' });
  const secret = crypto.diffieHellman({ privateKey, publicKey: phoneKey });
  const key = relayHkdf(secret, crypto.createHash('sha256').update(requestBody).digest(), SEAL_INFO);
  const iv = crypto.randomBytes(IV_BYTES);
  const cipher = crypto.createCipheriv('aes-256-gcm', key, iv);
  const sealed = Buffer.concat([iv, cipher.update(response.authToken, 'utf8'), cipher.final(), cipher.getAuthTag()]);

  const payload = JSON.stringify({
    v: PAIR_PROOF_VERSION,
    pcId: response.pcId,
    pcName: response.pcName,
    key: publicKey.export({ format: 'der', type: 'spki' }).toString('base64'),
    sealedToken: sealed.toString('base64')
  });
  return {
    proof: {
      payload,
      cert: new crypto.X509Certificate(identity.certPem).raw.toString('base64'),
      signature: crypto.sign('sha256', pairProofSignInput(requestBody, payload), identity.keyPem).toString('base64')
    }
  };
}
