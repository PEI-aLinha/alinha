import { useId, useState } from 'react'
import { Link, useLocation, useNavigate } from 'react-router'
import { Check, CircleAlert, X } from 'lucide-react'
import { errorMessage, useHost } from '@alinha/plugin-sdk'
import { AIBadge, Button, TextInput } from '@alinha/ui'
import { useActionResult, type ActionOutcome, type ProposedAction } from './api'
import { ActionFields, fieldError, fieldValues } from './ActionFields'
import { areaPath } from './area'

const STATE_LABEL: Readonly<Record<Exclude<ProposedAction['state'], 'pending'>, string>> = {
  executed: 'Feito',
  dismissed: 'Não executado',
  failed: 'Não foi possível concluir',
  superseded: 'Substituído por uma proposta mais recente',
}

const FALLBACK_LABELS: Readonly<Record<string, string>> = { email: 'E-mail', phone: 'Telefone', name: 'Nome' }
const fallbackLabel = (key: string) => FALLBACK_LABELS[key] ?? key.charAt(0).toUpperCase() + key.slice(1)

/** What will happen, one line per value, with the labels the core built (never the raw parameter names). */
function Details({ details }: { details: ProposedAction['details'] }) {
  const lines = details.filter((d) => d.value.trim() !== '')
  if (lines.length === 0) return null
  return (
    <dl className="grid grid-cols-[auto_1fr] gap-x-3 gap-y-0.5 text-[0.8125rem]">
      {lines.map((d) => (
        <div key={d.label} className="contents">
          <dt className="font-bold text-ink-soft">{d.label}</dt>
          <dd className="break-words">{d.value}</dd>
        </div>
      ))}
    </dl>
  )
}

/**
 * A proposed operation the person confirms (never run on its own). `navigate` goes to the page in the current area;
 * `write` calls the action's own endpoint with the person's session, with the values of the card's form. Personal values (e-mail...) are typed here and go
 * only into that request, never to the AI. The outcome is reported to the core, which keeps the state.
 */
export function ActionCard({ conversationId, action, canAct }: { conversationId: string; action: ProposedAction; canAct: boolean }) {
  const { api, organization } = useHost()
  const navigate = useNavigate()
  const { pathname } = useLocation()
  const report = useActionResult()
  const [local, setLocal] = useState<ProposedAction['state'] | null>(null)
  const [values, setValues] = useState<Readonly<Record<string, string>>>({})
  const [edited, setEdited] = useState<Readonly<Record<string, string>>>({})
  const [touched, setTouched] = useState(false)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const baseId = useId()

  const state = local ?? action.state
  const form = action.fields ?? []
  const finish = async (outcome: ActionOutcome) => {
    try {
      const params = outcome === 'executed' && form.length > 0 ? fieldValues(edited, form) : undefined
      await report.mutateAsync({ id: conversationId, actionId: action.id, outcome, params })
    } catch {
      // The operation itself is already done (or refused): the card still shows it.
    }
    setLocal(outcome)
  }

  const fields = action.personalFields ?? []
  const personal = [...new Set([...action.personalParams, ...fields.map((f) => f.name)])]
    .map((name) => ({ name, label: fields.find((f) => f.name === name)?.label ?? fallbackLabel(name) }))
  const missing = personal.filter((p) => !values[p.name]?.trim())

  const confirm = async () => {
    setTouched(true)
    if (missing.length > 0 || busy || form.some((field) => fieldError(edited, field))) return
    setBusy(true)
    setError(null)
    try {
      if (action.kind === 'navigate') {
        if (!organization || !action.route) throw new Error('Sem destino')
        navigate(areaPath(pathname, organization.slug, action.route))
      } else {
        const request = action.request
        if (!request) throw new Error('Sem pedido')
        const typed = Object.fromEntries(personal.map((p) => [p.name, values[p.name].trim()]))
        await api(request.path, {
          method: request.method,
          headers: { 'Content-Type': 'application/json' },
          // The form is the whole truth for its own fields: a cleared optional value must not come back from the body.
          body: JSON.stringify({
            ...Object.fromEntries(Object.entries(request.body ?? {}).filter(([key]) => !form.some((field) => field.name === key))),
            ...fieldValues(edited, form),
            ...typed,
          }),
        })
      }
      await finish('executed')
    } catch (e) {
      // Not reported yet: the core's states are final (409), so reporting `failed` here would make a retry that
      // works impossible to record. The card stays open with the error; `failed` is reported if the person gives up.
      setError(errorMessage(e))
    } finally {
      setBusy(false)
    }
  }

  const dismiss = async () => {
    setBusy(true)
    await finish(error ? 'failed' : 'dismissed')
    setBusy(false)
  }

  const frame = 'flex max-w-[85%] flex-col gap-2 self-start rounded-[12px] border border-brand-soft bg-paper px-3.5 py-3'
  if (state !== 'pending') {
    return (
      <section aria-label={`Operação proposta: ${action.title}`} className={frame}>
        <div className="flex items-center gap-2"><AIBadge kind="proposal" /><span className="text-[0.8125rem] font-bold">{action.title}</span></div>
        <p className="flex items-center gap-1.5 text-[0.8125rem] font-semibold text-ink-soft">
          {state === 'executed' ? <Check className="size-4 text-brand" aria-hidden /> : <CircleAlert className="size-4" aria-hidden />}
          {STATE_LABEL[state]}
        </p>
        {state === 'executed' && <Details details={action.details ?? []} />}
        {state === 'executed' && action.resultRoute && organization && (
          <Link to={areaPath(pathname, organization.slug, action.resultRoute)} className="self-start text-[0.8125rem] font-bold text-brand underline underline-offset-2">
            Abrir a página
          </Link>
        )}
        {state === 'failed' && <p className="text-[0.75rem] text-ink-soft">Pode pedir de novo ao assistente.</p>}
      </section>
    )
  }

  return (
    <section aria-label={`Operação proposta: ${action.title}`} className={frame}>
      <div className="flex items-center gap-2"><AIBadge kind="proposal" /><span className="text-[0.8125rem] font-extrabold">{action.title}</span></div>
      {form.length > 0 && canAct ? (
        <ActionFields fields={form} values={edited} showErrors={touched} disabled={busy}
          onChange={(name, value) => setEdited((v) => ({ ...v, [name]: value }))} />
      ) : (
        <>
          <p className="text-[0.8125rem] leading-normal">{action.summary}</p>
          <Details details={action.details ?? []} />
        </>
      )}
      {canAct && personal.map(({ name: p, label }) => {
        const id = `${baseId}-${p}`
        const invalid = touched && !values[p]?.trim()
        return (
          <div key={p} className="flex flex-col gap-1">
            <label htmlFor={id} className="text-[0.75rem] font-bold text-ink-soft">{label}</label>
            <TextInput
              id={id}
              type={p === 'email' ? 'email' : 'text'}
              value={values[p] ?? ''}
              onChange={(e) => setValues((v) => ({ ...v, [p]: e.target.value }))}
              aria-invalid={invalid || undefined}
              aria-describedby={invalid ? `${id}-err` : undefined}
              disabled={busy}
            />
            {invalid && <span id={`${id}-err`} role="alert" className="text-[0.75rem] font-semibold text-danger">Preencha este campo.</span>}
          </div>
        )
      })}
      {error && <p role="alert" className="text-[0.8125rem] font-semibold text-danger">{error}</p>}
      {canAct && (
        <div className="flex flex-wrap gap-2">
          <Button size="sm" disabled={busy} onClick={() => void confirm()} aria-label={`Confirmar: ${action.title}`}
            icon={<Check className="size-4" aria-hidden />}>Confirmar</Button>
          <Button size="sm" variant="ghost" disabled={busy} onClick={() => void dismiss()} aria-label={`Agora não: ${action.title}`}
            icon={<X className="size-4" aria-hidden />}>Agora não</Button>
        </div>
      )}
    </section>
  )
}
