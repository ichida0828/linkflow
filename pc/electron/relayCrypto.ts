import crypto from 'node:crypto';

/** E2E リレーパケットのバージョン番号（v2: セッション鍵ハンドシェイク付き） */
export const RELAY_PACKET_VERSION = 0x02;

/** パケット方向: PC -> Android */
export const RELAY_DIRECTION_PC_TO_ANDROID = 0x00;
/** パケット方向: Android -> PC */
export const RELAY_DIRECTION_ANDROID_TO_PC = 0x01;

export type RelayDirection =
  | typeof RELAY_DIRECTION_PC_TO_ANDROID
  | typeof RELAY_DIRECTION_ANDROID_TO_PC;

/** HELLO パケットの種別バイト（ヘッダ 2 バイト目。データパケットでは方向バイトが入る位置） */
export const RELAY_HELLO_TYPE = 0xf0;
/** HELLO の role: PC */
export const RELAY_ROLE_PC = 0x00;
/** HELLO の role: Android */
export const RELAY_ROLE_ANDROID = 0x01;

export type RelayRole = typeof RELAY_ROLE_PC | typeof RELAY_ROLE_ANDROID;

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
  HTTP_ERR: 0x16,
  /** WebRTC P2P のシグナリング（UTF-8 JSON。docs/protocol.md 13 節） */
  WEBRTC_SIGNAL: 0x20
} as const;

/** HTTP チャンク分割の上限サイズ（512 KiB） */
export const RELAY_HTTP_CHUNK_MAX_BYTES = 512 * 1024;

const RELAY_HEADER_BYTES = 2;
const RELAY_NONCE_BYTES = 12;
const RELAY_GCM_TAG_BYTES = 16;
const RELAY_MIN_PACKET_BYTES = RELAY_HEADER_BYTES + RELAY_NONCE_BYTES + RELAY_GCM_TAG_BYTES;
/** 接続ごとのランダム nonce 長 */
export const RELAY_SESSION_NONCE_BYTES = 32;
const RELAY_HELLO_MAC_BYTES = 32;
/** HELLO パケット長: 2(ヘッダ) + 1(role) + 32 + 32 + 32(MAC) = 99（MAC 対象は先頭 67 bytes） */
export const RELAY_HELLO_PACKET_BYTES = 3 + RELAY_SESSION_NONCE_BYTES * 2 + RELAY_HELLO_MAC_BYTES;
const RELAY_HELLO_MAC_INPUT_BYTES = RELAY_HELLO_PACKET_BYTES - RELAY_HELLO_MAC_BYTES;

export interface RelayDerivedCredentials {
  roomId: string;
  authProof: string;
  /** HELLO パケットの HMAC 鍵 */
  helloMacKey: Buffer;
  /** セッション鍵導出の基底鍵 */
  baseKey: Buffer;
}

/** HKDF-SHA256（RFC 5869）。salt が空のときは Node 側も 0 埋めの扱いになる。 */
export function relayHkdf(ikm: Buffer, salt: Buffer, info: string, length = 32): Buffer {
  return Buffer.from(crypto.hkdfSync('sha256', ikm, salt, Buffer.from(info, 'utf8'), length));
}

/**
 * ペアリング共通鍵 authToken（64桁 hex = 32 bytes）から
 * roomId, authProof（v1 から不変）と、v2 の helloMacKey / baseKey を導出する。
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

  const empty = Buffer.alloc(0);
  const helloMacKey = relayHkdf(authTokenBytes, empty, 'linkflow-relay-hello-v2');
  const baseKey = relayHkdf(authTokenBytes, empty, 'linkflow-relay-base-v2');

  return { roomId, authProof, helloMacKey, baseKey };
}

/**
 * 両者の nonce（PC 側が先頭）から方向別セッション鍵を導出する。
 */
export function deriveRelaySessionKeys(
  baseKey: Buffer,
  pcNonce: Buffer,
  androidNonce: Buffer
): { pcToAndroid: Buffer; androidToPc: Buffer } {
  const salt = Buffer.concat([pcNonce, androidNonce]);
  return {
    pcToAndroid: relayHkdf(baseKey, salt, 'linkflow-relay-pc-to-android-v2'),
    androidToPc: relayHkdf(baseKey, salt, 'linkflow-relay-android-to-pc-v2')
  };
}

/**
 * HELLO パケット（99 bytes）を組み立てる。
 * [0x02][0xF0][role][myNonce 32][seenPeerNonce 32（未知なら全 0）][HMAC-SHA256(helloMacKey, 先頭 67 bytes)]
 */
export function buildRelayHello(
  helloMacKey: Buffer,
  role: RelayRole,
  myNonce: Buffer,
  seenPeerNonce: Buffer | null
): Buffer {
  if (myNonce.length !== RELAY_SESSION_NONCE_BYTES) {
    throw new Error('nonce は 32 バイトである必要があります。');
  }
  if (seenPeerNonce !== null && seenPeerNonce.length !== RELAY_SESSION_NONCE_BYTES) {
    throw new Error('seenPeerNonce は 32 バイトである必要があります。');
  }
  const body = Buffer.concat([
    Buffer.from([RELAY_PACKET_VERSION, RELAY_HELLO_TYPE, role]),
    myNonce,
    seenPeerNonce ?? Buffer.alloc(RELAY_SESSION_NONCE_BYTES)
  ]);
  const mac = crypto.createHmac('sha256', helloMacKey).update(body).digest();
  return Buffer.concat([body, mac]);
}

export interface ParsedRelayHello {
  role: number;
  nonce: Buffer;
  /** 相手が把握している「自分の nonce」（未知なら全 0） */
  seenPeerNonce: Buffer;
}

/**
 * HELLO を検証して中身を返す。長さ・版・種別・role・MAC のいずれかが不正なら null（例外は出さない）。
 */
export function parseRelayHello(
  helloMacKey: Buffer,
  packet: Buffer,
  expectedPeerRole: RelayRole
): ParsedRelayHello | null {
  if (!Buffer.isBuffer(packet) || packet.length !== RELAY_HELLO_PACKET_BYTES) return null;
  if (packet[0] !== RELAY_PACKET_VERSION || packet[1] !== RELAY_HELLO_TYPE) return null;
  if (packet[2] !== expectedPeerRole) return null;
  const expectedMac = crypto
    .createHmac('sha256', helloMacKey)
    .update(packet.subarray(0, RELAY_HELLO_MAC_INPUT_BYTES))
    .digest();
  const actualMac = packet.subarray(RELAY_HELLO_MAC_INPUT_BYTES);
  if (!crypto.timingSafeEqual(expectedMac, actualMac)) return null;
  return {
    role: packet[2],
    nonce: Buffer.from(packet.subarray(3, 3 + RELAY_SESSION_NONCE_BYTES)),
    seenPeerNonce: Buffer.from(
      packet.subarray(3 + RELAY_SESSION_NONCE_BYTES, 3 + RELAY_SESSION_NONCE_BYTES * 2)
    )
  };
}

export interface RelaySessionOptions {
  helloMacKey: Buffer;
  baseKey: Buffer;
  localRole: RelayRole;
  /** テスト用。省略時は接続ごとに 32 バイトの乱数を生成する。 */
  localNonce?: Buffer;
}

export interface RelayHelloResult {
  /** HELLO が有効（MAC・role・長さが正しい）だったか */
  valid: boolean;
  /** 新しい peer nonce によりセッション鍵が張り直されたか */
  newSession: boolean;
  /** 返信すべき HELLO（不要なら null） */
  reply: Buffer | null;
}

/**
 * 1 本のリレー WebSocket 接続に対する E2E セッション。
 * HELLO ハンドシェイクで方向別セッション鍵を導出し、AES-256-GCM で暗号化・復号する。
 * データパケット: [0x02][direction][12B nonce = 4B 0 + 8B BE counter][ciphertext][16B tag]、AAD = 先頭 2 bytes
 */
export class RelaySession {
  private nonce: Buffer;
  private readonly helloMacKey: Buffer;
  private readonly baseKey: Buffer;
  private readonly localRole: RelayRole;
  private readonly localDirection: RelayDirection;
  private readonly peerDirection: RelayDirection;
  private peerNonce: Buffer | null = null;
  /** 相手に「受け取った」と返した（seen に入れて送った）最後の相手 nonce */
  private confirmedPeerNonce: Buffer | null = null;
  /** 今の localNonce と組み合わせて鍵を作ったことのある相手 nonce */
  private readonly usedPeerNonces = new Set<string>();
  private outboundKey: Buffer | null = null;
  private inboundKey: Buffer | null = null;
  private txCounter = 0n;
  private lastRxCounter = 0n;

  constructor(options: RelaySessionOptions) {
    this.helloMacKey = Buffer.from(options.helloMacKey);
    this.baseKey = Buffer.from(options.baseKey);
    this.localRole = options.localRole;
    this.localDirection =
      options.localRole === RELAY_ROLE_PC ? RELAY_DIRECTION_PC_TO_ANDROID : RELAY_DIRECTION_ANDROID_TO_PC;
    this.peerDirection =
      options.localRole === RELAY_ROLE_PC ? RELAY_DIRECTION_ANDROID_TO_PC : RELAY_DIRECTION_PC_TO_ANDROID;
    if (options.localNonce !== undefined) {
      if (options.localNonce.length !== RELAY_SESSION_NONCE_BYTES) {
        throw new Error('localNonce は 32 バイトである必要があります。');
      }
      this.nonce = Buffer.from(options.localNonce);
    } else {
      this.nonce = crypto.randomBytes(RELAY_SESSION_NONCE_BYTES);
    }
  }

  get localNonce(): Buffer {
    return this.nonce;
  }

  /** 相手 nonce が確定し、データを送受信できる状態か */
  get isEstablished(): boolean {
    return this.peerNonce !== null;
  }

  getPeerNonce(): Buffer | null {
    return this.peerNonce ? Buffer.from(this.peerNonce) : null;
  }

  /** 確立済みの相手 nonce（なければ全 0）を seen に入れた HELLO を作る。 */
  createHello(): Buffer {
    return this.helloFor(this.peerNonce);
  }

  private helloFor(seen: Buffer | null): Buffer {
    if (seen) this.confirmedPeerNonce = seen;
    return buildRelayHello(this.helloMacKey, this.localRole, this.nonce, seen);
  }

  /**
   * 受信した HELLO を処理する。不正な HELLO は無視（valid=false）。
   * HELLO は録画して送り直せるので、seen に今の localNonce が入っているもの（＝今の接続への返事）でだけ鍵を作る。
   * それ以外には、相手の nonce を seen に入れた HELLO を返して、返事を求める。
   * 同じ localNonce で一度使った相手 nonce には戻らない（同じ鍵でカウンタが 0 に戻るのを防ぐ）。
   */
  handleHello(packet: Buffer): RelayHelloResult {
    const peerRole = this.localRole === RELAY_ROLE_PC ? RELAY_ROLE_ANDROID : RELAY_ROLE_PC;
    const hello = parseRelayHello(this.helloMacKey, packet, peerRole);
    if (!hello) return { valid: false, newSession: false, reply: null };

    const isCurrent = this.peerNonce !== null && this.peerNonce.equals(hello.nonce);
    const nonceId = hello.nonce.toString('hex');
    if (!isCurrent && this.usedPeerNonces.has(nonceId)) {
      return { valid: false, newSession: false, reply: null };
    }
    if (!hello.seenPeerNonce.equals(this.nonce)) {
      return { valid: true, newSession: false, reply: this.helloFor(hello.nonce) };
    }
    if (isCurrent) return { valid: true, newSession: false, reply: null };

    this.peerNonce = hello.nonce;
    this.usedPeerNonces.add(nonceId);
    const pcNonce = this.localRole === RELAY_ROLE_PC ? this.nonce : hello.nonce;
    const androidNonce = this.localRole === RELAY_ROLE_PC ? hello.nonce : this.nonce;
    const keys = deriveRelaySessionKeys(this.baseKey, pcNonce, androidNonce);
    this.outboundKey = this.localRole === RELAY_ROLE_PC ? keys.pcToAndroid : keys.androidToPc;
    this.inboundKey = this.localRole === RELAY_ROLE_PC ? keys.androidToPc : keys.pcToAndroid;
    this.txCounter = 0n;
    this.lastRxCounter = 0n;
    // 相手の nonce をまだ返していなければ返す（相手も、これを受け取るまで鍵を作らない）
    const confirmed = this.confirmedPeerNonce?.equals(hello.nonce) === true;
    return { valid: true, newSession: true, reply: confirmed ? null : this.helloFor(hello.nonce) };
  }

  /**
   * セッションを破棄する（相手がオフラインになったとき）。
   * 「オフライン」の知らせは中継が送るもので信用できないため、localNonce も作り直し、同じ鍵が二度とできないようにする。
   */
  dropSession(): void {
    this.nonce = crypto.randomBytes(RELAY_SESSION_NONCE_BYTES);
    this.usedPeerNonces.clear();
    this.confirmedPeerNonce = null;
    this.peerNonce = null;
    this.outboundKey = null;
    this.inboundKey = null;
    this.txCounter = 0n;
    this.lastRxCounter = 0n;
  }

  /**
   * 平文を暗号化して DATA パケットを作る。セッション未確立なら例外。
   * counterOverride は固定テストベクタ検証用（通常は 1,2,... を自動採番）。
   */
  encrypt(plaintext: Buffer, counterOverride?: bigint): Buffer {
    if (!this.outboundKey) {
      throw new Error('E2E セッションが未確立です。');
    }
    let counter: bigint;
    if (counterOverride !== undefined) {
      counter = counterOverride;
    } else {
      this.txCounter += 1n;
      counter = this.txCounter;
    }
    const nonce = Buffer.alloc(RELAY_NONCE_BYTES);
    nonce.writeBigUInt64BE(counter, 4);
    const header = Buffer.from([RELAY_PACKET_VERSION, this.localDirection]);
    const cipher = crypto.createCipheriv('aes-256-gcm', this.outboundKey, nonce);
    cipher.setAAD(header);
    const ciphertext = Buffer.concat([cipher.update(plaintext), cipher.final()]);
    return Buffer.concat([header, nonce, ciphertext, cipher.getAuthTag()]);
  }

  /**
   * DATA パケットを検証・復号する。
   * バージョン不一致（v1 含む）、方向不一致、counter が現セッションの最終値以下、GCM 認証失敗は例外。
   * 旧セッションのパケットは鍵が違うため認証に失敗して捨てられる。
   */
  decrypt(packet: Buffer): Buffer {
    if (!this.inboundKey) {
      throw new Error('E2E セッションが未確立です。');
    }
    if (!Buffer.isBuffer(packet) || packet.length < RELAY_MIN_PACKET_BYTES) {
      throw new Error('リレーパケットのサイズが不足しています。');
    }
    if (packet[0] !== RELAY_PACKET_VERSION) {
      throw new Error(`未対応のリレーパケットバージョンです: ${packet[0]}`);
    }
    if (packet[1] !== this.peerDirection) {
      throw new Error(`リレーパケットの方向が不正です: ${packet[1]}`);
    }
    const header = packet.subarray(0, RELAY_HEADER_BYTES);
    const nonce = packet.subarray(RELAY_HEADER_BYTES, RELAY_HEADER_BYTES + RELAY_NONCE_BYTES);
    if (nonce.readUInt32BE(0) !== 0) {
      throw new Error('リレーパケットの nonce 形式が不正です。');
    }
    const counter = nonce.readBigUInt64BE(4);
    if (counter === 0n || counter <= this.lastRxCounter) {
      throw new Error('リプレイパケットを検出したため破棄しました。');
    }
    const ciphertext = packet.subarray(RELAY_HEADER_BYTES + RELAY_NONCE_BYTES, packet.length - RELAY_GCM_TAG_BYTES);
    const authTag = packet.subarray(packet.length - RELAY_GCM_TAG_BYTES);

    // 改ざんパケットでカウンタを汚染しないよう、GCM 認証に成功してから更新する
    const decipher = crypto.createDecipheriv('aes-256-gcm', this.inboundKey, nonce);
    decipher.setAAD(header);
    decipher.setAuthTag(authTag);
    const plaintext = Buffer.concat([decipher.update(ciphertext), decipher.final()]);
    this.lastRxCounter = counter;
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
