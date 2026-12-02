import React from 'react';
import { Field, Segment, Switch } from '../ui/parts';

/** 設定の詳細画面で使う、行を縦に並べる枠 */
export const SetCard: React.FC<{ children: React.ReactNode }> = ({ children }) => (
  <div className="list">{children}</div>
);

/** 見出し・説明・右側のコントロール・下の追加要素を持つ 1 行 */
export const SetItem: React.FC<{
  label: string;
  desc?: string;
  control?: React.ReactNode;
  children?: React.ReactNode;
}> = ({ label, desc, control, children }) => (
  <div className="set-item">
    <div className="set-item-head">
      <div className="set-item-text">
        <div className="set-item-label">{label}</div>
        {desc && <div className="set-item-desc">{desc}</div>}
      </div>
      {control}
    </div>
    {children}
  </div>
);

export const ToggleItem: React.FC<{
  label: string;
  desc?: string;
  checked: boolean;
  onChange: (next: boolean) => void;
  disabled?: boolean;
}> = ({ label, desc, checked, onChange, disabled }) => (
  <SetItem
    label={label}
    desc={desc}
    control={<Switch checked={checked} onChange={onChange} label={label} disabled={disabled} />}
  />
);

export function SegItem<T extends string | number>({
  label,
  desc,
  options,
  value,
  onChange,
  disabled
}: {
  label: string;
  desc?: string;
  options: ReadonlyArray<{ value: T; label: string }>;
  value: T | null;
  onChange: (next: T) => void;
  disabled?: boolean;
}): React.ReactElement {
  return (
    <SetItem label={label} desc={desc}>
      <Segment options={options} value={value} onChange={onChange} label={label} disabled={disabled} />
    </SetItem>
  );
}

/** 入力欄＋ボタン（＋追加ボタン）の行 */
export const FieldItem: React.FC<{
  label: string;
  desc?: string;
  value: string;
  onChange: (next: string) => void;
  placeholder?: string;
  buttonLabel: string;
  onSubmit: () => void;
  buttonDisabled?: boolean;
  disabled?: boolean;
  primary?: boolean;
  extra?: React.ReactNode;
}> = ({
  label,
  desc,
  value,
  onChange,
  placeholder,
  buttonLabel,
  onSubmit,
  buttonDisabled,
  disabled,
  primary,
  extra
}) => (
  <SetItem label={label} desc={desc}>
    <form
      className="input-row"
      onSubmit={(e) => {
        e.preventDefault();
        if (!buttonDisabled && !disabled) onSubmit();
      }}
    >
      <Field
        label={label}
        small
        mono
        value={value}
        placeholder={placeholder}
        disabled={disabled}
        onChange={(e) => onChange(e.target.value)}
      />
      <button
        type="submit"
        className={`btn sm${primary ? ' pri' : ''}`}
        disabled={disabled || buttonDisabled}
      >
        {buttonLabel}
      </button>
      {extra}
    </form>
  </SetItem>
);

/** 説明＋右側のボタン 1 つの行 */
export const ActionItem: React.FC<{
  label: string;
  desc?: string;
  buttonLabel: string;
  onClick: () => void;
  primary?: boolean;
  disabled?: boolean;
  children?: React.ReactNode;
}> = ({ label, desc, buttonLabel, onClick, primary, disabled, children }) => (
  <SetItem
    label={label}
    desc={desc}
    control={
      <button type="button" className={`btn sm${primary ? ' pri' : ''}`} disabled={disabled} onClick={onClick}>
        {buttonLabel}
      </button>
    }
  >
    {children}
  </SetItem>
);

export const SliderItem: React.FC<{
  label: string;
  valueText: string;
  min: number;
  max: number;
  step?: number;
  value: number;
  onChange: (next: number) => void;
  disabled?: boolean;
}> = ({ label, valueText, min, max, step = 1, value, onChange, disabled }) => (
  <SetItem label={label} control={<span className="muted text-13" style={{ fontVariantNumeric: 'tabular-nums' }}>{valueText}</span>}>
    <label>
      <span className="sr-only">{label}</span>
      <input
        className="range"
        type="range"
        min={min}
        max={max}
        step={step}
        value={value}
        disabled={disabled}
        onChange={(e) => onChange(Number(e.target.value))}
      />
    </label>
  </SetItem>
);
