import { useId, useState } from 'react'
import { useLocation, useNavigate } from 'react-router'
import { Check, CircleAlert, X } from 'lucide-react'
import { errorMessage, useHost } from '@alinha/plugin-sdk'
import { AIBadge, Button, TextInput } from '@alinha/ui'
import { useActionResult, type ActionOutcome, type ProposedAction } from './api'
import { areaPath } from './area'

const PERSONAL_LABELS: Readonly<Record<string, string>> = { email: 'E-mail', phone: 'Telefone', name: 'Nome' }

const STATE_LABEL: Readonly<Record<Exclude<ProposedAction['state'], 'pending'>, string>> = {
  executed: 'Feito',
  dismissed: 'Não executado',
  failed: 'Não foi possível concluir',
}

const label = (key: string) => PERSONAL_LABELS[key] ?? key.charAt(0).toUpperCase() + key.slice(1)
const show = (value: unknown) => (Array.isArray(value) ? value.join(', ') : typeof value === 'object' && value !== null ? JSON.stringify(value) : String(value))

function Params({ params }: { params: ProposedAction['params'] }) {
  const entries = Object.entries(params).filter(([, v]) => v !== null && v !== undefined && v !== '')
  if (entries.length === 0) return null
  return (
    <dl className="grid grid-cols-[auto_1fr] gap-x-3 gap-y-0.5 text-[0.8125rem]">
      {entries.map(([k, v]) => (
        <div key={k} className="contents">
          <dt className="font-bold text-ink-soft">{label(k)}</dt>
          <dd className="break-words">{show(v)}</dd>
        </div>
      ))}
    </dl>
  )
}

/**
 * A proposed operation the person confirms (never run on its own). `navigate` goes to the page in the current area;
 * `write` calls the action's own endpoint with the person's session. Personal values (e-mail...) are typed here and go
 * only into that request, never to the AI. The outcome is reported to the core, which keeps the state.
 */
export function ActionCard({ conversationId, action, canAct }: { conversationId: string; action: ProposedAction; canAct: boolean }) {
  const { api, organization } = useHost()
  const navigate = useNavigate()
  const { pathname } = useLocation()
  const report = useActionResult()
  const [local, setLocal] = useState<ProposedAction['state'] | null>(null)
  /** After a failed attempt the card stays open (the core already holds `failed`), so the person can retry. */
  const [retrying, setRetrying] = useState(false)
  const [values, setValues] = useState<Readonly<Record<string, string>>>({})
  const [touched, setTouched] = useState(false)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const baseId = useId()

  const state = retrying ? 'pending' : local ?? action.state
  const finish = async (outcome: ActionOutcome) => {
    try {
      await report.mutateAsync({ id: conversationId, actionId: action.id, outcome })
    } catch {
      // The operation itself is already done (or refused): the card still shows it.
    }
    setRetrying(false)
    setLocal(outcome)
  }

  const missing = action.personalParams.filter((p) => !values[p]?.trim())

  const confirm = async () => {
    setTouched(true)
    if (missing.length > 0 || busy) return
    setBusy(true)
    setError(null)
    try {
      if (action.kind === 'navigate') {
        if (!organization || !action.route) throw new Error('Sem destino')
        navigate(areaPath(pathname, organization.slug, action.route))
      } else {
        const request = action.request
        if (!request) throw new Error('Sem pedido')
        const personal = Object.fromEntries(action.personalParams.map((p) => [p, values[p].trim()]))
        await api(request.path, {
          method: request.method,
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ ...(request.body ?? {}), ...personal }),
        })
      }
      await finish('executed')
    } catch (e) {
      setError(errorMessage(e))
      setRetrying(true)
      report.mutate({ id: conversationId, actionId: action.id, outcome: 'failed' })
    } finally {
      setBusy(false)
    }
  }

  const dismiss = async () => {
    setBusy(true)
    await finish('dismissed')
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
      </section>
    )
  }

  return (
    <section aria-label={`Operação proposta: ${action.title}`} className={frame}>
      <div className="flex items-center gap-2"><AIBadge kind="proposal" /><span className="text-[0.875rem] font-extrabold">{action.title}</span></div>
      <p className="text-[0.8125rem] leading-normal">{action.summary}</p>
      <Params params={action.params} />
      {canAct && action.personalParams.map((p) => {
        const id = `${baseId}-${p}`
        const invalid = touched && !values[p]?.trim()
        return (
          <div key={p} className="flex flex-col gap-1">
            <label htmlFor={id} className="text-[0.75rem] font-bold text-ink-soft">{label(p)}</label>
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
