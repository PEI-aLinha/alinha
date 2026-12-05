import { useId, type ReactNode } from 'react'

/**
 * A titled group of fields: a `fieldset`, so the title names the group for screen readers. Layout only, the controls
 * come from Field, TextInput and the others. Put `twoColumns` on a wrapper for fields that sit side by side.
 */
export function Section({ title, description, children }: { title: string; description?: string; children: ReactNode }) {
  const descriptionId = useId()
  return (
    <fieldset aria-describedby={description ? descriptionId : undefined} className="flex min-w-0 flex-col gap-4">
      <legend className="mb-1 text-base font-bold text-ink">{title}</legend>
      {description && <p id={descriptionId} className="-mt-2 text-sm text-ink-soft">{description}</p>}
      {children}
    </fieldset>
  )
}

/** Class for a wrapper that puts two fields side by side from the md breakpoint and stacks them below it. */
export const twoColumns = 'grid items-start gap-4 md:grid-cols-2'
