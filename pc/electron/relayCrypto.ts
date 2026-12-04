import crypto from 'node:crypto';

/** E2E リレーパケットのバージョン番号 */
export const RELAY_PACKET_VERSION = 0x01;

/** パケット方向: PC -> Android */
export const RELAY_DIRECTION_PC_TO_ANDROID = 0x00;
/** パケット方向: Android -> PC */
export const RELAY_DIRECTION_ANDROID_TO_PC = 0x01;

export type RelayDirection =
  | typeof RELAY_DIRECTION_PC_TO_ANDROID
  | typeof RELAY_DIRECTION_ANDROID_TO_PC;

/** 復号後内部フレームの種別バイト */
export const RELAY_FRAME_TYPES = {
  WS_JSON: 0x01,
  PC_SCREEN_CTRL: 0x02,
  PC_SCREEN_FRAME: 0x03,
  HTTP_REQ_START: 0x10,
  HTTP_REQ_CHUNK: 0x11,
  HTTP_REQ_END: 0x12,
  HTTP_RES_START: 0x13,
  HTTP_RES_CHUNK: 0x14,
  HTTP_RES_END: 0x15,
  HTTP_ERR: 0x16
} as const;

export type RelayFrameType = (typeof RELAY_FRAME_TYPES)[keyof typeof RELAY_FRAME_TYPES];

/** HTTP チャンク分割の上限サイズ（512 KiB） */
export const RELAY_HTTP_CHUNK_MAX_BYTES = 512 * 1024;

const RELAY_HEADER_BYTES = 2;
const RELAY_NONCE_BYTES = 12;
const RELAY_SESSION_PREFIX_BYTES = 4;
const RELAY_GCM_TAG_BYTES = 16;
const RELAY_MIN_PACKET_BYTES = RELAY_HEADER_BYTES + RELAY_NONCE_BYTES + RELAY_GCM_TAG_BYTES;
const MAX_TRACKED_REPLAY_SESSIONS = 128;

export interface RelayDerivedCredentials {
  roomId: string;
  authProof: string;
  e2eKey: Buffer;
}

/**
 * ペアリング共通鍵 authToken（64桁 hex = 32 bytes）から
 * roomId, authProof, E2E 暗号鍵（AES-256-GCM 32 bytes）を導出する。
 */
export function deriveRelayCredentials(authToken: string): RelayDerivedCredentials {
  if (typeof authToken !== 'string' || !/^[0-9a-f]{64}$/i.test(authToken)) {
    throw new Error('authToken は 64 桁の hex 文字列である必要があります。');
  }
  const authTokenBytes = Buffer.from(authToken.toLowerCase(), 'hex');

  const roomId = crypto
    .createHmac('sha256', authTokenBytes)
    .update(Buffer.from('linkflow-relay-room-v1', 'utf8'))
    .digest('hex');

  const authProof = crypto
    .createHmac('sha256', authTokenBytes)
    .update(Buffer.from('linkflow-relay-auth-v1', 'utf8'))
    .digest('hex');

  const e2eKey = Buffer.from(
    crypto.hkdfSync(
      'sha256',
      authTokenBytes,
      Buffer.from('linkflow-e2e-v1', 'utf8'),
      Buffer.from('aes-256-gcm', 'utf8'),
      32
    )
  );

  return { roomId, authProof, e2eKey };
}

export interface RelayCipherOptions {
  e2eKey: Buffer;
  localDirection: RelayDirection;
  sessionPrefix?: Buffer;
}

/**
 * AES-256-GCM による E2E 暗号化・復号・リプレイ攻撃防止を提供するクラス。
 * パケット形式: [1B version=0x01][1B direction][12B nonce][ciphertext...][16B GCM authTag]
 * AAD = [version, direction] (2 bytes)
 */
export class RelayCipher {
  private readonly e2eKey: Buffer;
  private readonly localDirection: RelayDirection;
  private readonly expectedPeerDirection: RelayDirection;
  private readonly sessionPrefix: Buffer;
  private txCounter = 0n;
  private readonly lastRxCounters = new Map<string, bigint>();

  constructor(options: RelayCipherOptions) {
    if (!Buffer.isBuffer(options.e2eKey) || options.e2eKey.length !== 32) {
      throw new Error('e2eKey は 32 バイトの Buffer である必要があります。');
    }
    this.e2eKey = Buffer.from(options.e2eKey);
    this.localDirection = options.localDirection;
    this.expectedPeerDirection =
      options.localDirection === RELAY_DIRECTION_PC_TO_ANDROID
        ? RELAY_DIRECTION_ANDROID_TO_PC
        : RELAY_DIRECTION_PC_TO_ANDROID;

    if (options.sessionPrefix !== undefined) {
      if (!Buffer.isBuffer(options.sessionPrefix) || options.sessionPrefix.length !== RELAY_SESSION_PREFIX_BYTES) {
        throw new Error('sessionPrefix は 4 バイトの Buffer である必要があります。');
      }
      this.sessionPrefix = Buffer.from(options.sessionPrefix);
    } else {
      this.sessionPrefix = crypto.randomBytes(RELAY_SESSION_PREFIX_BYTES);
    }
  }

  /**
   * 平文を暗号化し、E2E パケットバイナリを生成する。
   * nonceOverride は固定テストベクタ検証用。通常時は 4B sessionPrefix + 8B BigEndian counter (1,2,...) を自動生成する。
   */
  encrypt(plaintext: Buffer, nonceOverride?: Buffer): Buffer {
    let nonce: Buffer;
    if (nonceOverride !== undefined) {
      if (!Buffer.isBuffer(nonceOverride) || nonceOverride.length !== RELAY_NONCE_BYTES) {
        throw new Error('nonceOverride は 12 バイトである必要があります。');
      }
      nonce = nonceOverride;
    } else {
      this.txCounter += 1n;
      nonce = Buffer.allocUnsafe(RELAY_NONCE_BYTES);
      this.sessionPrefix.copy(nonce, 0);
      nonce.writeBigUInt64BE(this.txCounter, RELAY_SESSION_PREFIX_BYTES);
    }

    const header = Buffer.from([RELAY_PACKET_VERSION, this.localDirection]);
    const cipher = crypto.createCipheriv('aes-256-gcm', this.e2eKey, nonce);
    cipher.setAAD(header);
    const ciphertext = Buffer.concat([cipher.update(plaintext), cipher.final()]);
    const authTag = cipher.getAuthTag();
    return Buffer.concat([header, nonce, ciphertext, authTag]);
  }

  /**
   * E2E パケットを検証・復号する。
   * バージョン不一致、方向不一致、認証タグ検証失敗、リプレイ（counter <= lastCounter）は例外を送出する。
   */
  decrypt(packet: Buffer): Buffer {
    if (!Buffer.isBuffer(packet) || packet.length < RELAY_MIN_PACKET_BYTES) {
      throw new Error('リレーパケットのサイズが不足しています。');
    }

    const version = packet[0];
    if (version !== RELAY_PACKET_VERSION) {
      throw new Error(`未対応のリレーパケットバージョンです: ${version}`);
    }

    const direction = packet[1];
    if (direction !== this.expectedPeerDirection) {
      throw new Error(`リレーパケットの方向が不正です: ${direction}`);
    }

    const header = packet.subarray(0, RELAY_HEADER_BYTES);
    const nonce = packet.subarray(RELAY_HEADER_BYTES, RELAY_HEADER_BYTES + RELAY_NONCE_BYTES);
    const sessionPrefixHex = nonce.subarray(0, RELAY_SESSION_PREFIX_BYTES).toString('hex');
    const counter = nonce.readBigUInt64BE(RELAY_SESSION_PREFIX_BYTES);

    const lastCounter = this.lastRxCounters.get(sessionPrefixHex) ?? 0n;
    if (counter <= lastCounter) {
      throw new Error('リプレイパケットを検出したため破棄しました。');
    }

    const ciphertext = packet.subarray(
      RELAY_HEADER_BYTES + RELAY_NONCE_BYTES,
      packet.length - RELAY_GCM_TAG_BYTES
    );
    const authTag = packet.subarray(packet.length - RELAY_GCM_TAG_BYTES);

    // 改ざんパケットでカウンタ状態を汚染しないよう、必ず GCM 復号・認証成功後に記録を更新する
    const decipher = crypto.createDecipheriv('aes-256-gcm', this.e2eKey, nonce);
    decipher.setAAD(header);
    decipher.setAuthTag(authTag);
    const plaintext = Buffer.concat([decipher.update(ciphertext), decipher.final()]);

    if (!this.lastRxCounters.has(sessionPrefixHex) && this.lastRxCounters.size >= MAX_TRACKED_REPLAY_SESSIONS) {
      const oldestKey = this.lastRxCounters.keys().next().value;
      if (oldestKey !== undefined) {
        this.lastRxCounters.delete(oldestKey);
      }
    }
    this.lastRxCounters.set(sessionPrefixHex, counter);
    return plaintext;
  }
}

/**
 * 内部フレーム `[1B frameType][payload...]` をパックする。
 */
export function packRelayFrame(frameType: number, payload: Buffer): Buffer {
  const out = Buffer.allocUnsafe(1 + payload.length);
  out.writeUInt8(frameType & 0xff, 0);
  if (payload.length > 0) {
    payload.copy(out, 1);
  }
  return out;
}

/**
 * 内部フレーム `[1B frameType][payload...]` をアンパックする。
 */
export function unpackRelayFrame(frame: Buffer): { frameType: number; payload: Buffer } {
  if (!Buffer.isBuffer(frame) || frame.length < 1) {
    throw new Error('内部フレームが空です。');
  }
  return {
    frameType: frame.readUInt8(0),
    payload: frame.subarray(1)
  };
}

/**
 * JSON ペイロードの内部フレームをパックする。
 */
export function packRelayJsonFrame(frameType: number, payload: unknown): Buffer {
  const jsonBuf = Buffer.from(JSON.stringify(payload), 'utf8');
  return packRelayFrame(frameType, jsonBuf);
}

/**
 * HTTP チャンク内部フレーム `[1B frameType][1B idLen][utf8 id][chunk bytes]` をパックする。
 */
export function packRelayChunkFrame(frameType: number, id: string, chunk: Buffer): Buffer {
  const idBuf = Buffer.from(id, 'utf8');
  if (idBuf.length === 0 || idBuf.length > 255) {
    throw new Error('HTTP チャンクの id 長が不正です（1〜255 バイト）。');
  }
  if (chunk.length > RELAY_HTTP_CHUNK_MAX_BYTES) {
    throw new Error(`HTTP チャンクが上限（${RELAY_HTTP_CHUNK_MAX_BYTES} bytes）を超えています。`);
  }
  const out = Buffer.allocUnsafe(2 + idBuf.length + chunk.length);
  out.writeUInt8(frameType & 0xff, 0);
  out.writeUInt8(idBuf.length, 1);
  idBuf.copy(out, 2);
  if (chunk.length > 0) {
    chunk.copy(out, 2 + idBuf.length);
  }
  return out;
}

/**
 * HTTP チャンク内部フレームの payload 部分（`[1B idLen][utf8 id][chunk bytes]`）をアンパックする。
 */
export function unpackRelayChunkPayload(payload: Buffer): { id: string; chunk: Buffer } {
  if (!Buffer.isBuffer(payload) || payload.length < 2) {
    throw new Error('HTTP チャンクペイロードのサイズが不足しています。');
  }
  const idLen = payload.readUInt8(0);
  if (idLen === 0 || 1 + idLen > payload.length) {
    throw new Error('HTTP チャンクの idLen が不正です。');
  }
  return {
    id: payload.subarray(1, 1 + idLen).toString('utf8'),
    chunk: payload.subarray(1 + idLen)
  };
}
