import { Field, Select, TextInput } from '@alinha/ui'
import type { ProposedAction } from './api'

export type ActionField = NonNullable<ProposedAction['fields']>[number]
export type FieldValues = Readonly<Record<string, string>>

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

interface ActionFieldsProps {
  fields: readonly ActionField[]
  values: FieldValues
  onChange: (name: string, value: string) => void
  showErrors: boolean
  disabled: boolean
}

/** The card as a form: the proposed values, which the person may correct, and the empty ones they fill in. */
export function ActionFields({ fields, values, onChange, showErrors, disabled }: ActionFieldsProps) {
  return (
    <div className="flex w-full min-w-[min(22rem,70vw)] flex-col gap-2.5">
      {fields.map((field) => {
        const value = values[field.name] ?? String(field.value ?? '')
        return (
          <Field key={field.name} label={field.label} optional={!field.required} error={showErrors ? fieldError(values, field) : undefined}>
            {({ id, describedBy, invalid, required }) =>
              field.type === 'enum' ? (
                <Select id={id} size="sm" value={value} onChange={(v) => onChange(field.name, v)} options={[...field.options]}
                  invalid={invalid} describedBy={describedBy} required={required} disabled={disabled} />
              ) : (
                <TextInput id={id} inputMode={field.type === 'integer' ? 'numeric' : undefined} value={value}
                  maxLength={field.maxLength ?? undefined} onChange={(e) => onChange(field.name, e.target.value)}
                  invalid={invalid} aria-describedby={describedBy} aria-required={required || undefined} disabled={disabled} />
              )
            }
          </Field>
        )
      })}
    </div>
  )
}
