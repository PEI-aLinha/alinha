import * as ToggleGroup from '@radix-ui/react-toggle-group'
import { cn } from './cn'

export interface SegmentOption<T extends string> {
  value: T
  label: string
}

interface SegmentedProps<T extends string> {
  value: T | null
  onChange: (value: T) => void
  options: SegmentOption<T>[]
  ariaLabel?: string
  labelledBy?: string
  invalid?: boolean
  /** Full width, segments share the space. */
  block?: boolean
}

/**
 * Segmented control: paper-deep track, the active segment raised on paper. It does not use the brand fill, so it
 * never competes with the page's primary button.
 */
export function Segmented<T extends string>({ value, onChange, options, ariaLabel, labelledBy, invalid, block }: SegmentedProps<T>) {
  return (
    <ToggleGroup.Root
      type="single"
      value={value ?? ''}
      // Radix sends '' when the active segment is pressed again: a segmented control always keeps one value.
      onValueChange={(v) => v && onChange(v as T)}
      aria-label={ariaLabel}
      aria-labelledby={labelledBy}
      className={cn('inline-flex gap-1 rounded-[12px] bg-paper-deep/70 p-1', block && 'flex w-full', invalid && 'ring-1 ring-danger')}
    >
      {options.map((o) => (
        <ToggleGroup.Item
          key={o.value}
          value={o.value}
          className={cn(
            'rounded-[9px] px-[18px] py-2 text-[0.9375rem] font-bold text-ink-soft transition-colors duration-150',
            'hover:text-ink data-[state=on]:bg-paper data-[state=on]:text-brand',
            'data-[state=on]:shadow-[0_1px_3px_rgb(var(--shadow-rgb)/0.14)] data-[state=on]:ring-1 data-[state=on]:ring-brand/35',
            block && 'flex-1',
          )}
        >
          {o.label}
        </ToggleGroup.Item>
      ))}
    </ToggleGroup.Root>
  )
}
