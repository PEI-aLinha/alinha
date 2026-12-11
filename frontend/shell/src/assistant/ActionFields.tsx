import { useId } from 'react'
import { ChevronDown } from 'lucide-react'
import { cn } from '@alinha/ui'
import type { ProposedAction } from './api'

export type ActionField = NonNullable<ProposedAction['fields']>[number]
export type FieldValues = Readonly<Record<string, string>>

/** Texts longer than this take the whole row of the card. */
const WIDE_FIELD_LENGTH = 300

const text = (values: FieldValues, field: ActionField) => (values[field.name] ?? String(field.value ?? '')).trim()

/** Why a field cannot be sent as it is, in Portuguese; undefined when it can. */
export function fieldError(values: FieldValues, field: ActionField): string | undefined {
  const value = text(values, field)
  if (!value) return field.required ? 'Preencha este campo.' : undefined
  if (field.type !== 'integer') return undefined
  const number = Number(value)
  const low = field.minimum ?? Number.MIN_SAFE_INTEGER
  const high = field.maximum ?? Number.MAX_SAFE_INTEGER
  return Number.isInteger(number) && number >= low && number <= high ? undefined : `Escreva um número entre ${low} e ${high}.`
}

/** The values to send, by param name: what is empty is left out, an integer goes as a number. */
export function fieldValues(values: FieldValues, fields: readonly ActionField[]): Record<string, string | number> {
  return Object.fromEntries(
    fields.flatMap((field) => {
      const value = text(values, field)
      return value ? [[field.name, field.type === 'integer' ? Number(value) : value]] : []
    }),
  )
}

export const FIELD_LABEL = 'text-[0.6875rem] font-extrabold uppercase tracking-[0.08em] text-muted'

/** One underlined input of a card: the line turns to the brand colour while a required value is still missing. */
export const fieldControl = (invalid: boolean, missing: boolean) =>
  cn(
    'w-full min-w-0 border-0 border-b-[1.5px] bg-transparent py-1 text-[0.9375rem] font-semibold text-ink outline-none',
    'placeholder:font-normal placeholder:text-muted focus:border-brand disabled:opacity-60',
    invalid ? 'border-danger' : missing ? 'border-brand' : 'border-line-soft',
  )

interface ActionFieldsProps {
  fields: readonly ActionField[]
  values: FieldValues
  onChange: (name: string, value: string) => void
  showErrors: boolean
  disabled: boolean
}

/** The card as a form: the proposed values, which the person may correct, and the empty ones they fill in. */
export function ActionFields({ fields, values, onChange, showErrors, disabled }: ActionFieldsProps) {
  const baseId = useId()
  return (
    <div className="grid grid-cols-2 gap-x-5 gap-y-3">
      {fields.map((field) => {
        const id = `${baseId}-${field.name}`
        const value = values[field.name] ?? String(field.value ?? '')
        const error = showErrors ? fieldError(values, field) : undefined
        const shared = {
          id,
          value,
          disabled,
          'aria-invalid': !!error || undefined,
          'aria-required': field.required || undefined,
          'aria-describedby': error ? `${id}-error` : undefined,
          className: fieldControl(!!error, field.required && !value.trim()),
        }
        return (
          <div key={field.name} className={cn('flex min-w-0 flex-col', (field.maxLength ?? 0) > WIDE_FIELD_LENGTH && 'col-span-2')}>
            <label htmlFor={id} className={FIELD_LABEL}>{field.label}</label>
            {field.type === 'enum' ? (
              <span className="relative">
                <select {...shared} onChange={(e) => onChange(field.name, e.target.value)} className={cn(shared.className, 'appearance-none pr-6')}>
                  {!value && <option value="">Escolher…</option>}
                  {field.options.map((o) => <option key={o.value} value={o.value}>{o.label}</option>)}
                </select>
                <ChevronDown className="pointer-events-none absolute right-0 top-2 size-4 text-muted" aria-hidden />
              </span>
            ) : (
              <input {...shared} type="text" inputMode={field.type === 'integer' ? 'numeric' : undefined}
                placeholder={field.required ? 'Por preencher' : 'Opcional'} maxLength={field.maxLength ?? undefined}
                onChange={(e) => onChange(field.name, e.target.value)} />
            )}
            {error && <p id={`${id}-error`} role="alert" className="mt-1 text-[0.75rem] font-semibold text-danger">{error}</p>}
          </div>
        )
      })}
    </div>
  )
}
