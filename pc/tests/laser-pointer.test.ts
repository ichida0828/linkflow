import { describe, expect, it } from 'vitest';
import { isValidRemoteInput } from '../electron/protocol';
import { applyLaserMove, pickLaserDisplay } from '../electron/laserPointerWindow';
import { LaserTrail, smoothToward, TRAIL_MS, TRAIL_POINTS } from '../src/laserMotion';
import { encodeWorkerCommand } from '../electron/remoteControl';

describe('isValidRemoteInput（レーザーポインター）', () => {
  it('laser_start は external / primary だけ受け付ける', () => {
    expect(isValidRemoteInput({ type: 'remote_input', action: 'laser_start', display: 'external' })).toBe(true);
    expect(isValidRemoteInput({ type: 'remote_input', action: 'laser_start', display: 'primary' })).toBe(true);
    expect(isValidRemoteInput({ type: 'remote_input', action: 'laser_start', display: 'other' })).toBe(false);
    expect(isValidRemoteInput({ type: 'remote_input', action: 'laser_start' })).toBe(false);
  });

  it('laser_move は -1〜1 の有限数だけ受け付ける', () => {
    expect(isValidRemoteInput({ type: 'remote_input', action: 'laser_move', dx: 0.012, dy: -0.004 })).toBe(true);
    expect(isValidRemoteInput({ type: 'remote_input', action: 'laser_move', dx: 1, dy: -1 })).toBe(true);
    expect(isValidRemoteInput({ type: 'remote_input', action: 'laser_move', dx: 1.01, dy: 0 })).toBe(false);
    expect(isValidRemoteInput({ type: 'remote_input', action: 'laser_move', dx: 0, dy: -2 })).toBe(false);
    expect(isValidRemoteInput({ type: 'remote_input', action: 'laser_move', dx: NaN, dy: 0 })).toBe(false);
    expect(isValidRemoteInput({ type: 'remote_input', action: 'laser_move', dx: 0, dy: Infinity })).toBe(false);
    expect(isValidRemoteInput({ type: 'remote_input', action: 'laser_move', dx: '0.1', dy: 0 })).toBe(false);
    expect(isValidRemoteInput({ type: 'remote_input', action: 'laser_move', dx: 0.1 })).toBe(false);
  });

  it('laser_stop は有効', () => {
    expect(isValidRemoteInput({ type: 'remote_input', action: 'laser_stop' })).toBe(true);
  });

  it('laser_* は PowerShell ワーカー向けにエンコードしない', () => {
    expect(() => encodeWorkerCommand(1, { action: 'laser_stop' })).toThrow();
  });
});

describe('pickLaserDisplay', () => {
  const primary = { id: 1, bounds: { x: 0, y: 0, width: 1920, height: 1080 } };
  const small = { id: 2, bounds: { x: 1920, y: 0, width: 1280, height: 720 } };
  const big = { id: 3, bounds: { x: 3200, y: 0, width: 2560, height: 1440 } };

  it('外部ディスプレイがなければプライマリ', () => {
    expect(pickLaserDisplay([primary], 1, 'external')?.id).toBe(1);
  });

  it('外部が 2 枚なら面積が大きい方', () => {
    expect(pickLaserDisplay([primary, small, big], 1, 'external')?.id).toBe(3);
  });

  it('primary 指定ならプライマリ', () => {
    expect(pickLaserDisplay([primary, small, big], 1, 'primary')?.id).toBe(1);
  });

  it('プライマリが先頭でなくても primaryId で選ぶ', () => {
    expect(pickLaserDisplay([small, primary], 1, 'external')?.id).toBe(2);
    expect(pickLaserDisplay([small, primary], 1, 'primary')?.id).toBe(1);
  });
});

describe('applyLaserMove', () => {
  it('割合の移動量で動かす', () => {
    const next = applyLaserMove({ x: 0.5, y: 0.5 }, 0.1, -0.2);
    expect(next.x).toBeCloseTo(0.6);
    expect(next.y).toBeCloseTo(0.3);
  });

  it('0〜1 の外へはみ出さない', () => {
    expect(applyLaserMove({ x: 0.95, y: 0.02 }, 0.5, -0.5)).toEqual({ x: 1, y: 0 });
  });
});

describe('smoothToward（点の補間）', () => {
  it('行き過ぎずに目標へ近づく', () => {
    let p = { x: 0, y: 1 };
    for (let i = 0; i < 20; i++) {
      const next = smoothToward(p, { x: 1, y: 0 }, 16);
      expect(next.x).toBeGreaterThan(p.x);
      expect(next.x).toBeLessThanOrEqual(1);
      expect(next.y).toBeLessThan(p.y);
      p = next;
    }
    expect(p.x).toBeCloseTo(1, 3);
    expect(p.y).toBeCloseTo(0, 3);
  });

  it('描画の間隔が違っても、同じ時間なら同じ位置になる', () => {
    const target = { x: 1, y: 1 };
    const once = smoothToward({ x: 0, y: 0 }, target, 16);
    const twice = smoothToward(smoothToward({ x: 0, y: 0 }, target, 8), target, 8);
    expect(twice.x).toBeCloseTo(once.x, 10);
  });
});

describe('LaserTrail（残像の尾）', () => {
  it('先頭は今の点、末尾は TRAIL_MS 前の位置', () => {
    const trail = new LaserTrail();
    for (let t = 0; t <= 320; t += 16) trail.push({ x: t / 1000, y: 0.5 }, t);
    const points = trail.points(320);
    expect(points).toHaveLength(TRAIL_POINTS);
    expect(points[0].x).toBeCloseTo(0.32);
    expect(points[TRAIL_POINTS - 1].x).toBeCloseTo((320 - TRAIL_MS) / 1000);
    for (let i = 1; i < points.length; i++) expect(points[i].x).toBeLessThan(points[i - 1].x);
  });

  it('止まったまま TRAIL_MS たつと、尾は点の位置に縮む', () => {
    const trail = new LaserTrail();
    trail.push({ x: 0, y: 0 }, 0);
    for (let t = 16; t <= 16 + TRAIL_MS + 16; t += 16) trail.push({ x: 0.4, y: 0.6 }, t);
    for (const p of trail.points(16 + TRAIL_MS + 16)) {
      expect(p.x).toBeCloseTo(0.4);
      expect(p.y).toBeCloseTo(0.6);
    }
  });

  it('消したあとは前の位置から尾を引かない', () => {
    const trail = new LaserTrail();
    trail.push({ x: 0, y: 0 }, 0);
    trail.clear();
    expect(trail.points(10)).toEqual([]);
    trail.push({ x: 0.5, y: 0.5 }, 16);
    expect(trail.points(16).every((p) => p.x === 0.5 && p.y === 0.5)).toBe(true);
  });
});
