import crypto from 'node:crypto';
import http from 'node:http';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { WebSocket, WebSocketServer, type RawData } from 'ws';
import { DeviceSession, type DeviceSessionHooks } from '../electron/deviceSession';
import {
  buildP2pSignal,
  P2P_ICE_SERVERS,
  P2P_MAX_FRAME_BYTES,
  P2P_MAX_SEGMENT_BYTES,
  P2P_SEG_FIRST,
  P2P_SEG_LAST,
  P2P_SEG_MIDDLE,
  P2P_SEG_WHOLE,
  P2pReassembler,
  parseP2pSignal,
  splitP2pFrame
} from '../electron/p2pFraming';
import {
  P2P_OPEN_TIMEOUT_MS,
  P2P_RETRY_BACKOFF_MS,
  P2pLink,
  type P2pHost,
  type P2pHostEvents
} from '../electron/p2pLink';
import { describeRoute } from '../src/ui/format';
import {
  deriveRelayCredentials,
  packRelayFrame,
  RELAY_FRAME_TYPES,
  RELAY_HELLO_PACKET_BYTES,
  RELAY_HELLO_TYPE,
  RELAY_ROLE_ANDROID,
  RelaySession,
  unpackRelayFrame
} from '../electron/relayCrypto';
import { RelayTunnelClient } from '../electron/relayTunnel';

// ===== 分割・再構成 =====

describe('P2P 分割・再構成（docs/protocol.md 13 節）', () => {
  it('60 KiB 以下は区切り 0x00 の単独 1 メッセージ（空フレームも）', () => {
    const empty = splitP2pFrame(Buffer.alloc(0));
    expect(empty).toHaveLength(1);
    expect(empty[0]).toEqual(Buffer.from([P2P_SEG_WHOLE]));

    const exact = Buffer.alloc(P2P_MAX_SEGMENT_BYTES, 7);
    const parts = splitP2pFrame(exact);
    expect(parts).toHaveLength(1);
    expect(parts[0][0]).toBe(P2P_SEG_WHOLE);
    expect(parts[0].length).toBe(1 + P2P_MAX_SEGMENT_BYTES);
  });

  it('60 KiB を超えると 最初(0x01) / 途中(0x02) / 最後(0x03) に分かれ、各本体は最大 60 KiB', () => {
    const frame = Buffer.alloc(P2P_MAX_SEGMENT_BYTES * 2 + 5, 1);
    const parts = splitP2pFrame(frame);
    expect(parts.map((p) => p[0])).toEqual([P2P_SEG_FIRST, P2P_SEG_MIDDLE, P2P_SEG_LAST]);
    expect(parts.map((p) => p.length - 1)).toEqual([P2P_MAX_SEGMENT_BYTES, P2P_MAX_SEGMENT_BYTES, 5]);

    const two = splitP2pFrame(Buffer.alloc(P2P_MAX_SEGMENT_BYTES + 1, 2));
    expect(two.map((p) => p[0])).toEqual([P2P_SEG_FIRST, P2P_SEG_LAST]);
  });

  it('分割したものを再構成すると元に戻る（ランダム 1 MiB・境界サイズ）', () => {
    for (const size of [0, 1, P2P_MAX_SEGMENT_BYTES - 1, P2P_MAX_SEGMENT_BYTES, P2P_MAX_SEGMENT_BYTES + 1, 1024 * 1024]) {
      const frame = crypto.randomBytes(size);
      const re = new P2pReassembler();
      let out: Buffer | null = null;
      const parts = splitP2pFrame(frame);
      parts.forEach((p, i) => {
        const r = re.push(p);
        if (i < parts.length - 1) expect(r).toBeNull();
        else out = r;
      });
      expect(out).not.toBeNull();
      expect(Buffer.compare(out!, frame)).toBe(0);
      expect(re.isAssembling()).toBe(false);
    }
  });

  it('4 MiB ちょうどは通り、超えるフレームは送信側で例外になる', () => {
    const atLimit = Buffer.alloc(P2P_MAX_FRAME_BYTES, 3);
    const re = new P2pReassembler();
    let out: Buffer | null = null;
    for (const p of splitP2pFrame(atLimit)) out = re.push(p);
    expect(out?.length).toBe(P2P_MAX_FRAME_BYTES);
    expect(() => splitP2pFrame(Buffer.alloc(P2P_MAX_FRAME_BYTES + 1))).toThrow();
  });

  it('再構成の上限（4 MiB）を超える受信は途中経過ごと捨てる', () => {
    const re = new P2pReassembler(100);
    expect(re.push(Buffer.concat([Buffer.from([P2P_SEG_FIRST]), Buffer.alloc(60)]))).toBeNull();
    expect(re.isAssembling()).toBe(true);
    expect(re.push(Buffer.concat([Buffer.from([P2P_SEG_LAST]), Buffer.alloc(60)]))).toBeNull();
    expect(re.isAssembling()).toBe(false);
    // 単独でも上限超えは捨てる
    expect(re.push(Buffer.concat([Buffer.from([P2P_SEG_WHOLE]), Buffer.alloc(101)]))).toBeNull();
  });

  it('不正な並び（最初なしの途中・最後、未知の区切り、空メッセージ）は無視し、組み立て途中なら捨てる', () => {
    const re = new P2pReassembler();
    expect(re.push(Buffer.from([P2P_SEG_MIDDLE, 1]))).toBeNull();
    expect(re.push(Buffer.from([P2P_SEG_LAST, 1]))).toBeNull();
    expect(re.push(Buffer.alloc(0))).toBeNull();
    expect(re.push(Buffer.from([0x09, 1]))).toBeNull();

    // 組み立て途中に未知の区切りが来たら途中経過を捨てる
    re.push(Buffer.from([P2P_SEG_FIRST, 1, 2]));
    expect(re.isAssembling()).toBe(true);
    expect(re.push(Buffer.from([0x7f]))).toBeNull();
    expect(re.isAssembling()).toBe(false);
    expect(re.push(Buffer.from([P2P_SEG_LAST, 3]))).toBeNull();

    // 組み立て途中に単独が来たら、途中経過を捨てて単独を受理する
    re.push(Buffer.from([P2P_SEG_FIRST, 1]));
    expect(re.push(Buffer.from([P2P_SEG_WHOLE, 9, 9]))).toEqual(Buffer.from([9, 9]));
    expect(re.isAssembling()).toBe(false);
  });

  it('再構成の結果は入力バッファと領域を共有しない（再利用されても壊れない）', () => {
    const re = new P2pReassembler();
    const msg = Buffer.from([P2P_SEG_WHOLE, 1, 2, 3]);
    const out = re.push(msg)!;
    msg[1] = 99;
    expect(out).toEqual(Buffer.from([1, 2, 3]));
  });
});

// ===== シグナリングの解析 =====

describe('P2P シグナリングの解析', () => {
  const parse = (v: unknown) => parseP2pSignal(Buffer.from(typeof v === 'string' ? v : JSON.stringify(v), 'utf8'));

  it('p2p_hello（v:1）・answer・ice・close を解析する', () => {
    expect(parse({ t: 'p2p_hello', v: 1 })).toEqual({ t: 'p2p_hello', v: 1 });
    expect(parse({ t: 'answer', sdp: 'v=0' })).toEqual({ t: 'answer', sdp: 'v=0' });
    expect(parse({ t: 'ice', candidate: 'candidate:1', sdpMid: '0', sdpMLineIndex: 0 })).toEqual({
      t: 'ice',
      candidate: 'candidate:1',
      sdpMid: '0',
      sdpMLineIndex: 0
    });
    expect(parse({ t: 'close' })).toEqual({ t: 'close' });
  });

  it('ice の sdpMid / sdpMLineIndex は省略・不正なら null にし、空の candidate（収集終了）は通す', () => {
    expect(parse({ t: 'ice', candidate: '' })).toEqual({
      t: 'ice',
      candidate: '',
      sdpMid: null,
      sdpMLineIndex: null
    });
    expect(parse({ t: 'ice', candidate: 'c', sdpMid: 5, sdpMLineIndex: -1 })).toEqual({
      t: 'ice',
      candidate: 'c',
      sdpMid: null,
      sdpMLineIndex: null
    });
    expect(parse({ t: 'ice', candidate: 'c', sdpMLineIndex: 1.5 })).toMatchObject({ sdpMLineIndex: null });
  });

  it('未知の版・種類・型違い・壊れた JSON・空・大きすぎるものは null（無視）', () => {
    expect(parse({ t: 'p2p_hello', v: 2 })).toBeNull();
    expect(parse({ t: 'p2p_hello' })).toBeNull();
    expect(parse({ t: 'offer', sdp: 'v=0' })).toBeNull(); // PC は offer 側なので受けない
    expect(parse({ t: 'answer' })).toBeNull();
    expect(parse({ t: 'answer', sdp: '' })).toBeNull();
    expect(parse({ t: 'ice', candidate: 1 })).toBeNull();
    expect(parse({ t: 'zzz' })).toBeNull();
    expect(parse('[1,2]')).toBeNull();
    expect(parse('null')).toBeNull();
    expect(parse('{broken')).toBeNull();
    expect(parseP2pSignal(Buffer.alloc(0))).toBeNull();
    expect(parseP2pSignal(Buffer.from(`{"t":"answer","sdp":"${'a'.repeat(70 * 1024)}"}`))).toBeNull();
  });

  it('送るシグナリングは仕様どおりの JSON になり、STUN は 2 つだけ（TURN なし）', () => {
    expect(JSON.parse(buildP2pSignal({ t: 'offer', sdp: 'v=0' }).toString('utf8'))).toEqual({
      t: 'offer',
      sdp: 'v=0'
    });
    expect(JSON.parse(buildP2pSignal({ t: 'close' }).toString('utf8'))).toEqual({ t: 'close' });
    expect(P2P_ICE_SERVERS.map((s) => s.urls)).toEqual([
      'stun:stun.cloudflare.com:3478',
      'stun:stun.l.google.com:19302'
    ]);
  });
});

// ===== 状態遷移 =====

class FakeHost implements P2pHost {
  started = false;
  closed = false;
  received: Array<Record<string, unknown>> = [];
  sent: Buffer[] = [];
  failSendAfter = Infinity;
  constructor(readonly events: P2pHostEvents) {}
  start(): void {
    this.started = true;
  }
  signal(msg: Record<string, unknown>): void {
    this.received.push(msg);
  }
  send(data: Buffer): boolean {
    if (this.sent.length >= this.failSendAfter) return false;
    this.sent.push(data);
    return true;
  }
  bufferedAmount(): number {
    return 123;
  }
  close(): void {
    this.closed = true;
  }
}

const sig = (v: unknown) => Buffer.from(JSON.stringify(v), 'utf8');

function makeLink() {
  const hosts: FakeHost[] = [];
  const signals: Array<Record<string, unknown>> = [];
  const frames: Buffer[] = [];
  const openChanges: boolean[] = [];
  const link = new P2pLink({
    createHost: (events) => {
      const h = new FakeHost(events);
      hosts.push(h);
      return h;
    },
    sendSignal: (payload) => {
      signals.push(JSON.parse(payload.toString('utf8')));
      return true;
    },
    onFrame: (f) => frames.push(f),
    onOpenChanged: (o) => openChanges.push(o)
  });
  return { link, hosts, signals, frames, openChanges };
}

describe('P2pLink: 状態遷移', () => {
  beforeEach(() => {
    vi.useFakeTimers();
    vi.setSystemTime(new Date('2026-12-18T00:00:00Z'));
  });
  afterEach(() => {
    vi.useRealTimers();
  });

  it('p2p_hello で PC が offer 側として始め、offer / ice をシグナリングで返し、answer / ice を渡す', () => {
    const { link, hosts, signals } = makeLink();
    link.handleSignal(sig({ t: 'p2p_hello', v: 1 }));
    expect(link.getPhase()).toBe('connecting');
    expect(hosts).toHaveLength(1);
    expect(hosts[0].started).toBe(true);

    hosts[0].events.onSignal({ t: 'offer', sdp: 'OFFER' });
    hosts[0].events.onSignal({ t: 'ice', candidate: 'cand', sdpMid: '0', sdpMLineIndex: 0 });
    expect(signals).toEqual([
      { t: 'offer', sdp: 'OFFER' },
      { t: 'ice', candidate: 'cand', sdpMid: '0', sdpMLineIndex: 0 }
    ]);

    link.handleSignal(sig({ t: 'answer', sdp: 'ANSWER' }));
    link.handleSignal(sig({ t: 'ice', candidate: 'c2', sdpMid: '0', sdpMLineIndex: 0 }));
    expect(hosts[0].received).toEqual([
      { t: 'answer', sdp: 'ANSWER' },
      { t: 'ice', candidate: 'c2', sdpMid: '0', sdpMLineIndex: 0 }
    ]);
  });

  it('不正な hello（版違い・壊れた JSON）や、connecting でない時の answer は何も起こさない', () => {
    const { link, hosts } = makeLink();
    link.handleSignal(sig({ t: 'p2p_hello', v: 9 }));
    link.handleSignal(Buffer.from('xx'));
    link.handleSignal(sig({ t: 'answer', sdp: 'A' }));
    expect(hosts).toHaveLength(0);
    expect(link.getPhase()).toBe('idle');
  });

  it('DataChannel が開くと open になり、分割して送り、受信は再構成してフレームとして渡す', () => {
    const { link, hosts, frames, openChanges } = makeLink();
    link.handleSignal(sig({ t: 'p2p_hello', v: 1 }));
    expect(link.send(Buffer.from([1]))).toBe(false); // まだ開いていない

    hosts[0].events.onOpen();
    expect(link.isOpen()).toBe(true);
    expect(openChanges).toEqual([true]);
    // 開いたらタイムアウトでは閉じない
    vi.advanceTimersByTime(P2P_OPEN_TIMEOUT_MS * 2);
    expect(link.isOpen()).toBe(true);

    const big = crypto.randomBytes(P2P_MAX_SEGMENT_BYTES * 2 + 10);
    expect(link.send(big)).toBe(true);
    expect(hosts[0].sent).toHaveLength(3);
    expect(link.bufferedAmount()).toBe(123);

    // 送ったものを受信側として戻すと同じフレームになる
    for (const part of hosts[0].sent) hosts[0].events.onMessage(part);
    expect(frames).toHaveLength(1);
    expect(Buffer.compare(frames[0], big)).toBe(0);
  });

  it('10 秒以内に開かなければあきらめて close を送り、5 分間は hello を無視する', () => {
    const { link, hosts, signals, openChanges } = makeLink();
    link.handleSignal(sig({ t: 'p2p_hello', v: 1 }));
    vi.advanceTimersByTime(P2P_OPEN_TIMEOUT_MS - 1);
    expect(link.getPhase()).toBe('connecting');
    vi.advanceTimersByTime(1);
    expect(link.getPhase()).toBe('idle');
    expect(hosts[0].closed).toBe(true);
    expect(signals).toEqual([{ t: 'close' }]);
    expect(openChanges).toEqual([]); // 開いていないので通知しない
    expect(link.isInBackoff()).toBe(true);

    link.handleSignal(sig({ t: 'p2p_hello', v: 1 }));
    expect(hosts).toHaveLength(1);

    // あきらめた時点（10 秒）から 5 分。その 1ms 前まではまだ待つ
    vi.advanceTimersByTime(P2P_RETRY_BACKOFF_MS - 1);
    link.handleSignal(sig({ t: 'p2p_hello', v: 1 }));
    expect(hosts).toHaveLength(1);

    vi.advanceTimersByTime(2);
    link.handleSignal(sig({ t: 'p2p_hello', v: 1 }));
    expect(hosts).toHaveLength(2);
    expect(link.getPhase()).toBe('connecting');
  });

  it('中継につなぎ直したら（onRelayReconnected）待ち時間なしで再試行できる', () => {
    const { link, hosts } = makeLink();
    link.handleSignal(sig({ t: 'p2p_hello', v: 1 }));
    vi.advanceTimersByTime(P2P_OPEN_TIMEOUT_MS);
    link.handleSignal(sig({ t: 'p2p_hello', v: 1 }));
    expect(hosts).toHaveLength(1);

    link.onRelayReconnected();
    expect(link.isInBackoff()).toBe(false);
    link.handleSignal(sig({ t: 'p2p_hello', v: 1 }));
    expect(hosts).toHaveLength(2);
  });

  it('つなぐ途中で host が失敗（ICE failed 等）したときも待ち時間を置く', () => {
    const { link, hosts, signals } = makeLink();
    link.handleSignal(sig({ t: 'p2p_hello', v: 1 }));
    hosts[0].events.onClosed();
    expect(link.getPhase()).toBe('idle');
    expect(signals).toEqual([{ t: 'close' }]);
    expect(link.isInBackoff()).toBe(true);
  });

  it('開いたあとに切れたら、すぐ中継へ戻し（通知 false）、待ち時間は置かない', () => {
    const { link, hosts, openChanges } = makeLink();
    link.handleSignal(sig({ t: 'p2p_hello', v: 1 }));
    hosts[0].events.onOpen();
    hosts[0].events.onClosed();
    expect(link.isOpen()).toBe(false);
    expect(openChanges).toEqual([true, false]);
    expect(hosts[0].closed).toBe(true);
    expect(link.isInBackoff()).toBe(false);
    expect(link.send(Buffer.from([1]))).toBe(false);

    link.handleSignal(sig({ t: 'p2p_hello', v: 1 }));
    expect(hosts).toHaveLength(2);
  });

  it('同じ Wi-Fi・テザリングで直結したら closeForDirect で閉じ、close を送る（待ち時間なし）', () => {
    const { link, hosts, signals, openChanges } = makeLink();
    link.handleSignal(sig({ t: 'p2p_hello', v: 1 }));
    hosts[0].events.onOpen();
    link.closeForDirect();
    expect(link.getPhase()).toBe('idle');
    expect(hosts[0].closed).toBe(true);
    expect(signals).toEqual([{ t: 'close' }]);
    expect(openChanges).toEqual([true, false]);
    expect(link.isInBackoff()).toBe(false);
    // idle での呼び出しは何もしない
    link.closeForDirect();
    expect(signals).toHaveLength(1);
  });

  it('相手の close で閉じる。開いたあとなら待ち時間なし、つなぐ途中なら待ち時間あり。close は送り返さない', () => {
    const a = makeLink();
    a.link.handleSignal(sig({ t: 'p2p_hello', v: 1 }));
    a.hosts[0].events.onOpen();
    a.link.handleSignal(sig({ t: 'close' }));
    expect(a.link.getPhase()).toBe('idle');
    expect(a.signals).toEqual([]);
    expect(a.link.isInBackoff()).toBe(false);
    expect(a.openChanges).toEqual([true, false]);

    const b = makeLink();
    b.link.handleSignal(sig({ t: 'p2p_hello', v: 1 }));
    b.link.handleSignal(sig({ t: 'close' }));
    expect(b.link.getPhase()).toBe('idle');
    expect(b.link.isInBackoff()).toBe(true);
  });

  it('接続中・開通中に hello が来たら、いまの試行を捨てて新しく始める', () => {
    const { link, hosts } = makeLink();
    link.handleSignal(sig({ t: 'p2p_hello', v: 1 }));
    link.handleSignal(sig({ t: 'p2p_hello', v: 1 }));
    expect(hosts).toHaveLength(2);
    expect(hosts[0].closed).toBe(true);
    // 古い host のイベントは無視される
    hosts[0].events.onOpen();
    expect(link.isOpen()).toBe(false);

    hosts[1].events.onOpen();
    link.handleSignal(sig({ t: 'p2p_hello', v: 1 }));
    expect(hosts).toHaveLength(3);
    expect(link.isOpen()).toBe(false);
  });

  it('送信の途中で host が失敗したら、その P2P は閉じて false を返す（中継へ戻る）', () => {
    const { link, hosts, openChanges, signals } = makeLink();
    link.handleSignal(sig({ t: 'p2p_hello', v: 1 }));
    hosts[0].events.onOpen();
    hosts[0].failSendAfter = 1;
    expect(link.send(Buffer.alloc(P2P_MAX_SEGMENT_BYTES * 3))).toBe(false);
    expect(link.isOpen()).toBe(false);
    expect(openChanges).toEqual([true, false]);
    expect(signals).toEqual([{ t: 'close' }]);
  });

  it('中継が切れたとき（closeForRelayDown）・dispose では close を送らずに閉じる', () => {
    const a = makeLink();
    a.link.handleSignal(sig({ t: 'p2p_hello', v: 1 }));
    a.hosts[0].events.onOpen();
    a.link.closeForRelayDown();
    expect(a.signals).toEqual([]);
    expect(a.openChanges).toEqual([true, false]);

    const b = makeLink();
    b.link.handleSignal(sig({ t: 'p2p_hello', v: 1 }));
    b.link.dispose();
    expect(b.hosts[0].closed).toBe(true);
    expect(b.signals).toEqual([]);
    b.link.handleSignal(sig({ t: 'p2p_hello', v: 1 }));
    expect(b.hosts).toHaveLength(1);
  });
});

// ===== 端末セッション（直結で閉じる・画質・4fps・経路表示）=====

describe('DeviceSession: P2P の経路・画質・制限', () => {
  function makeSession(overrides: Partial<DeviceSessionHooks> = {}) {
    const hosts: FakeHost[] = [];
    let direct = false;
    const qualities: string[] = [];
    const hooks: DeviceSessionHooks = {
      getSettings: () =>
        ({ relayEnabled: true, relayUrl: 'http://127.0.0.1:9' }) as unknown as ReturnType<DeviceSessionHooks['getSettings']>,
      getLocalPcPort: () => 1,
      getPcCertFingerprint: () => '',
      isSystemSuspended: () => false,
      hasDirectWs: () => direct,
      dispatchWs: () => {},
      onChanged: () => {},
      onScreenSubscriptionChanged: () => {},
      forceLowQuality: () => qualities.push('force-low'),
      setScreenQuality: (q) => qualities.push(q),
      createP2pHost: (events) => {
        const h = new FakeHost(events);
        hosts.push(h);
        return h;
      },
      ...overrides
    };
    const session = new DeviceSession(
      {
        deviceId: 'd1',
        deviceName: 'Phone',
        androidPort: 51821,
        androidCertFingerprint: 'a'.repeat(64),
        lastLanIp: null,
        authToken: 'b'.repeat(64),
        pairedAt: 0
      } as never,
      hooks,
      { getSettings: hooks.getSettings, notify: () => {} } as never
    );
    return { session, hosts, qualities, setDirect: (v: boolean) => (direct = v) };
  }

  it('p2p が開いている間は transport が "p2p" になり、画面の 4fps 制限が外れる', () => {
    const { session, hosts } = makeSession();
    session.syncRelay();
    const tunnel = session.relayTunnel!;
    // 中継の接続状態を差し替える（実ネットワークなしで経路の判断だけ試す）
    vi.spyOn(tunnel, 'isConnected').mockReturnValue(true);
    const sent: Buffer[] = [];
    vi.spyOn(tunnel, 'sendPcScreenFrame').mockImplementation((f) => {
      sent.push(f);
      return true;
    });
    session.relayScreenSubscribed = true;
    const net = {
      resolvedTransport: null,
      androidReachable: false,
      activeHost: null,
      lastKnockAt: null,
      pcHosts: [],
      tetheringGatewayIp: null
    } as never;

    expect(session.getConnectionState(net).transport).toBe('relay');
    // 中継のとき: 250ms 未満の 2 枚目は捨てる
    expect(session.forwardPcScreenFrame(Buffer.from([1]), 1000)).toBe(true);
    expect(session.forwardPcScreenFrame(Buffer.from([2]), 1100)).toBe(false);

    // P2P を開く
    tunnel['callbacks'].onWebrtcSignal?.(sig({ t: 'p2p_hello', v: 1 }));
    expect(hosts).toHaveLength(1);
    hosts[0].events.onOpen();
    expect(session.isP2pActive()).toBe(true);
    expect(session.getConnectionState(net).transport).toBe('p2p');
    // 端末が relay と報告し続けても、画面の表示は p2p
    session.transport = 'relay';
    expect(session.toSummary({ deviceId: 'd1', deviceName: 'Phone', androidPort: 1, lastLanIp: null, pairedAt: 0 } as never, true, net).transport).toBe('p2p');
    // P2P では 4fps 制限なし
    expect(session.forwardPcScreenFrame(Buffer.from([3]), 1200)).toBe(true);
    expect(session.forwardPcScreenFrame(Buffer.from([4]), 1210)).toBe(true);

    session.destroy();
  });

  it('P2P のときは画質 normal を受け付け、中継のときは low に固定する。P2P が切れたら low に戻す', () => {
    const { session, hosts, qualities } = makeSession();
    session.syncRelay();
    const tunnel = session.relayTunnel!;
    vi.spyOn(tunnel, 'isConnected').mockReturnValue(true);
    const onCtrl = (action: 'start' | 'quality', quality?: 'low' | 'normal') =>
      (tunnel as unknown as { callbacks: { onPcScreenControl: (c: unknown) => void } }).callbacks.onPcScreenControl({
        action,
        quality
      });

    onCtrl('start', 'normal');
    expect(qualities.pop()).toBe('force-low'); // 中継: normal を要求されても low

    (tunnel as never as { callbacks: { onWebrtcSignal: (b: Buffer) => void } }).callbacks.onWebrtcSignal(
      sig({ t: 'p2p_hello', v: 1 })
    );
    hosts[0].events.onOpen();
    onCtrl('quality', 'normal');
    expect(qualities.pop()).toBe('normal');
    onCtrl('quality', 'low');
    expect(qualities.pop()).toBe('low');
    onCtrl('quality'); // 指定なしは low
    expect(qualities.pop()).toBe('low');

    // P2P が切れる → 画面購読中なら low に戻す
    session.relayScreenSubscribed = true;
    hosts[0].events.onClosed();
    expect(qualities.pop()).toBe('force-low');
    session.destroy();
  });

  it('直結 WebSocket がつながったら P2P を閉じる', () => {
    const { session, hosts, setDirect } = makeSession();
    session.syncRelay();
    const tunnel = session.relayTunnel!;
    vi.spyOn(tunnel, 'isConnected').mockReturnValue(true);
    (tunnel as never as { callbacks: { onWebrtcSignal: (b: Buffer) => void } }).callbacks.onWebrtcSignal(
      sig({ t: 'p2p_hello', v: 1 })
    );
    hosts[0].events.onOpen();
    expect(session.isP2pActive()).toBe(true);

    setDirect(true);
    session.markWsConnected();
    expect(hosts[0].closed).toBe(true);
    expect(session.isP2pActive()).toBe(false);
    session.destroy();
  });

  it('createP2pHost が無い環境では hello を受けても P2P を使わない', () => {
    const { session } = makeSession({ createP2pHost: undefined });
    session.syncRelay();
    const tunnel = session.relayTunnel!;
    expect(() =>
      (tunnel as never as { callbacks: { onWebrtcSignal: (b: Buffer) => void } }).callbacks.onWebrtcSignal(
        sig({ t: 'p2p_hello', v: 1 })
      )
    ).not.toThrow();
    expect(session.isP2pActive()).toBe(false);
    session.destroy();
  });
});

describe('UI: 経路の表示', () => {
  it('transport "p2p" は「P2P」と表示する', () => {
    const r = describeRoute(true, 'p2p');
    expect(r.key).toBe('p2p');
    expect(r.short).toBe('P2P');
    expect(describeRoute(true, 'relay').short).toBe('クラウド中継');
    expect(describeRoute(false, 'p2p').key).toBe('none');
  });
});

// ===== 中継トンネル: 0x20 の送受信・P2P 経路への切り替え =====

function rawToBuffer(raw: RawData): Buffer {
  if (Buffer.isBuffer(raw)) return raw;
  if (Array.isArray(raw)) return Buffer.concat(raw);
  return Buffer.from(raw);
}

async function waitFor(pred: () => boolean, timeoutMs = 4000): Promise<void> {
  const start = Date.now();
  while (!pred()) {
    if (Date.now() - start > timeoutMs) throw new Error('条件待機がタイムアウトしました');
    await new Promise((r) => setTimeout(r, 15));
  }
}

/** PC と Android を 1 対 1 でつなぐだけの最小の中継（status 通知とバイナリ転送） */
async function startPairRelay() {
  const sockets: { pc: WebSocket | null; android: WebSocket | null } = { pc: null, android: null };
  const notify = () => {
    const pcOn = sockets.pc?.readyState === WebSocket.OPEN;
    const anOn = sockets.android?.readyState === WebSocket.OPEN;
    if (pcOn) sockets.pc!.send(JSON.stringify({ relay: 'status', peerOnline: anOn }));
    if (anOn) sockets.android!.send(JSON.stringify({ relay: 'status', peerOnline: pcOn }));
  };
  const server = http.createServer();
  const wss = new WebSocketServer({ noServer: true });
  server.on('upgrade', (req, socket, head) => {
    const url = new URL(req.url ?? '/', 'http://127.0.0.1');
    const role = url.searchParams.get('role') === 'android' ? 'android' : 'pc';
    wss.handleUpgrade(req, socket, head, (ws) => {
      sockets[role] = ws;
      notify();
      ws.on('message', (raw, isBinary) => {
        if (!isBinary) return;
        const target = role === 'pc' ? sockets.android : sockets.pc;
        if (target?.readyState === WebSocket.OPEN) target.send(rawToBuffer(raw), { binary: true });
      });
      ws.on('close', notify);
    });
  });
  await new Promise<void>((r) => server.listen(0, '127.0.0.1', r));
  const port = (server.address() as { port: number }).port;
  return {
    baseUrl: `http://127.0.0.1:${port}`,
    close: async () => {
      sockets.pc?.terminate();
      sockets.android?.terminate();
      await new Promise<void>((r) => wss.close(() => r()));
      await new Promise<void>((r) => server.close(() => r()));
    }
  };
}

describe('RelayTunnelClient: WEBRTC_SIGNAL (0x20) と P2P 経路', () => {
  const cleanups: Array<() => Promise<void> | void> = [];
  afterEach(async () => {
    while (cleanups.length) await cleanups.pop()!();
  });

  async function setup() {
    const relay = await startPairRelay();
    cleanups.push(() => relay.close());
    const authToken = '0123456789abcdef'.repeat(4);
    const creds = deriveRelayCredentials(authToken);

    const signals: Buffer[] = [];
    const wsJson: string[] = [];
    const tunnel = new RelayTunnelClient({
      relayUrl: relay.baseUrl,
      authToken,
      localPcPort: 1,
      pcCertFingerprint: 'a'.repeat(64),
      pingIntervalMs: 1000,
      onWebrtcSignal: (p) => signals.push(p),
      onWsJson: (t) => wsJson.push(t)
    });
    cleanups.push(() => tunnel.stop('idle'));

    // モック Android
    const session = new RelaySession({
      helloMacKey: creds.helloMacKey,
      baseKey: creds.baseKey,
      localRole: RELAY_ROLE_ANDROID
    });
    const androidFrames: Array<{ frameType: number; payload: Buffer }> = [];
    tunnel.start();
    const wsUrl = relay.baseUrl.replace('http', 'ws') + `/ws?room=${creds.roomId}&role=android`;
    const android = new WebSocket(wsUrl, { headers: { Authorization: `Bearer ${creds.authProof}` } });
    cleanups.push(() => android.terminate());
    android.on('message', (raw, isBinary) => {
      const buf = rawToBuffer(raw);
      if (!isBinary) {
        const obj = JSON.parse(buf.toString('utf8')) as { relay?: string; peerOnline?: boolean };
        if (obj.relay === 'status' && obj.peerOnline) android.send(session.createHello(), { binary: true });
        return;
      }
      if (buf.length === RELAY_HELLO_PACKET_BYTES && buf[1] === RELAY_HELLO_TYPE) {
        const r = session.handleHello(buf);
        if (r.reply) android.send(r.reply, { binary: true });
        return;
      }
      try {
        androidFrames.push(unpackRelayFrame(session.decrypt(buf)));
      } catch {
        // 復号できないものは無視
      }
    });
    await waitFor(() => tunnel.isConnected());
    const sendFromAndroid = (frameType: number, payload: Buffer) =>
      android.send(session.encrypt(packRelayFrame(frameType, payload)), { binary: true });
    return { tunnel, signals, wsJson, androidFrames, sendFromAndroid };
  }

  it('Android からの 0x20 を onWebrtcSignal へ渡し、sendWebrtcSignal は 0x20 で Android へ届く', async () => {
    const { tunnel, signals, androidFrames, sendFromAndroid } = await setup();
    sendFromAndroid(RELAY_FRAME_TYPES.WEBRTC_SIGNAL, sig({ t: 'p2p_hello', v: 1 }));
    await waitFor(() => signals.length === 1);
    expect(parseP2pSignal(signals[0])).toEqual({ t: 'p2p_hello', v: 1 });

    expect(tunnel.sendWebrtcSignal(buildP2pSignal({ t: 'offer', sdp: 'OFFER' }))).toBe(true);
    await waitFor(() => androidFrames.length === 1);
    expect(androidFrames[0].frameType).toBe(RELAY_FRAME_TYPES.WEBRTC_SIGNAL);
    expect(JSON.parse(androidFrames[0].payload.toString('utf8'))).toEqual({ t: 'offer', sdp: 'OFFER' });
  });

  it('P2P が開いている間は内部フレームを P2P へ送り（中継へは出さない）、閉じたら中継へ戻る', async () => {
    const { tunnel, androidFrames } = await setup();
    const p2pSent: Buffer[] = [];
    let open = true;
    tunnel.setP2pPath({
      isOpen: () => open,
      send: (f) => {
        p2pSent.push(f);
        return true;
      },
      bufferedAmount: () => 0
    });
    expect(tunnel.isP2pActive()).toBe(true);

    expect(tunnel.sendWsJson('{"type":"ping"}')).toBe(true);
    expect(tunnel.sendPcScreenFrame(Buffer.from([9, 9]))).toBe(true);
    expect(p2pSent.map((f) => f[0])).toEqual([RELAY_FRAME_TYPES.WS_JSON, RELAY_FRAME_TYPES.PC_SCREEN_FRAME]);
    await new Promise((r) => setTimeout(r, 150));
    expect(androidFrames).toHaveLength(0);

    // 送信待ちが溜まっているときは画面フレームだけ捨てる
    tunnel.setP2pPath({ isOpen: () => true, send: () => true, bufferedAmount: () => 10 * 1024 * 1024 });
    expect(tunnel.sendPcScreenFrame(Buffer.from([1]))).toBe(false);
    expect(tunnel.sendWsJson('{"type":"ping"}')).toBe(true);

    // 閉じたら中継（E2E 暗号化）で送る
    open = false;
    tunnel.setP2pPath({ isOpen: () => open, send: () => true, bufferedAmount: () => 0 });
    expect(tunnel.sendWsJson('{"type":"relay-path"}')).toBe(true);
    await waitFor(() => androidFrames.length === 1);
    expect(androidFrames[0].frameType).toBe(RELAY_FRAME_TYPES.WS_JSON);
    expect(androidFrames[0].payload.toString('utf8')).toBe('{"type":"relay-path"}');
  });

  it('P2P の送信に失敗したら、同じフレームを中継で送り直す', async () => {
    const { tunnel, androidFrames } = await setup();
    tunnel.setP2pPath({ isOpen: () => true, send: () => false, bufferedAmount: () => 0 });
    expect(tunnel.sendWsJson('{"type":"fallback"}')).toBe(true);
    await waitFor(() => androidFrames.length === 1);
    expect(androidFrames[0].payload.toString('utf8')).toBe('{"type":"fallback"}');
  });

  it('P2P で受け取った内部フレームを処理し、P2P 経由の 0x20 は無視する', async () => {
    const { tunnel, signals, wsJson } = await setup();
    tunnel.ingestP2pFrame(packRelayFrame(RELAY_FRAME_TYPES.WS_JSON, Buffer.from('{"type":"x"}', 'utf8')));
    expect(wsJson).toEqual(['{"type":"x"}']);
    tunnel.ingestP2pFrame(packRelayFrame(RELAY_FRAME_TYPES.WEBRTC_SIGNAL, sig({ t: 'p2p_hello', v: 1 })));
    expect(signals).toHaveLength(0);
    tunnel.ingestP2pFrame(Buffer.alloc(0)); // 空フレームは無視（例外なし）
  });
});
