import React from 'react';

/** カード（見出し＋見出し横バッジ＋右側の要素＋中身） */
export const Card: React.FC<{
  title?: string;
  titleBadge?: React.ReactNode;
  right?: React.ReactNode;
  className?: string;
  children?: React.ReactNode;
}> = ({ title, titleBadge, right, className, children }) => (
  <section className={`card${className ? ` ${className}` : ''}`}>
    {(title || titleBadge || right) && (
      <div className="card-head">
        <div className="card-title-group">
          {title && <h2 className="card-title">{title}</h2>}
          {titleBadge}
        </div>
        {right}
      </div>
    )}
    {children}
  </section>
);

export type PillTone = 'mute' | 'pri' | 'ok' | 'warn' | 'err';

/** 小さな状態ピル */
export const Pill: React.FC<{ tone?: PillTone; small?: boolean; children: React.ReactNode }> = ({
  tone = 'mute',
  small,
  children
}) => <span className={`pill${tone === 'mute' ? '' : ` ${tone}`}${small ? ' xs' : ''}`}>{children}</span>;

/** ON/OFF スイッチ（role="switch"） */
export const Switch: React.FC<{
  checked: boolean;
  onChange: (next: boolean) => void;
  label: string;
  disabled?: boolean;
}> = ({ checked, onChange, label, disabled }) => (
  <button
    type="button"
    role="switch"
    className="switch"
    aria-checked={checked}
    aria-label={label}
    disabled={disabled}
    onClick={() => onChange(!checked)}
  >
    <span className="switch-knob" />
  </button>
);

/** 選択肢が少ないときのセグメント */
export function Segment<T extends string | number>({
  options,
  value,
  onChange,
  label,
  disabled
}: {
  options: ReadonlyArray<{ value: T; label: string }>;
  value: T | null;
  onChange: (next: T) => void;
  label: string;
  disabled?: boolean;
}): React.ReactElement {
  return (
    <div className={`seg${disabled ? ' disabled' : ''}`} role="group" aria-label={label}>
      {options.map((o) => (
        <button
          key={String(o.value)}
          type="button"
          className="seg-btn"
          aria-pressed={value === o.value}
          disabled={disabled}
          onClick={() => onChange(o.value)}
        >
          {o.label}
        </button>
      ))}
    </div>
  );
}

/** 画面外ラベル付きの入力欄（ラベルは読み上げ用） */
export const Field: React.FC<
  React.InputHTMLAttributes<HTMLInputElement> & { label: string; small?: boolean; mono?: boolean }
> = ({ label, small, mono, className, ...rest }) => (
  <label>
    <span className="sr-only">{label}</span>
    <input
      {...rest}
      className={`input${small ? ' sm' : ''}${mono ? ' mono' : ''}${className ? ` ${className}` : ''}`}
    />
  </label>
);
