import { describe, expect, it } from 'vitest';
import { isValidRemoteInput } from '../electron/protocol';
import { applyLaserMove, pickLaserDisplay } from '../electron/laserPointerWindow';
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
