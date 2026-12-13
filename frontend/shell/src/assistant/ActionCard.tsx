import { useEffect, useId, useRef, useState } from 'react'
import { useQueryClient } from '@tanstack/react-query'
import { Link, useLocation, useNavigate } from 'react-router'
import { ArrowUpRight, Bell, Box, Check, CircleAlert, ClipboardCheck, FileText, ShieldAlert, UserPlus, type LucideIcon } from 'lucide-react'
import { ApiError, errorMessage, useHost } from '@alinha/plugin-sdk'
import { useActionResult, type ActionOutcome, type ProposedAction } from './api'
import { ActionFields, FIELD_LABEL, fieldControl, fieldError, fieldValues } from './ActionFields'
import { areaPath } from './area'
import { useOpenBeside, validPaneRoute } from './pane'
import { createdRecordId, useContinuation } from './continuation'
import { withTenant } from '../http'
import { usePortfolioActionResult } from './portfolio/api'

/** The client a portfolio card is for: from the card itself, never from the page or the session (ADR 0030). */
export interface CardClient { id: string; name: string }

const REPORT_FAILED: Readonly<Record<number, string>> = {
  404: 'Esta conversa já não existe, por isso o resultado não ficou guardado.',
  409: 'Esta proposta já tinha sido tratada noutro lado.',
  422: 'Não foi possível guardar o resultado desta proposta.',
}
const reportFailure = (e: unknown) => (e instanceof ApiError ? REPORT_FAILED[e.status] : undefined) ?? 'Não foi possível guardar o resultado desta proposta.'

const STATE_LABEL: Readonly<Record<Exclude<ProposedAction['state'], 'pending'>, string>> = {
  executed: 'Feito',
  dismissed: 'Não executado',
  failed: 'Não foi possível concluir',
  superseded: 'Substituído por uma proposta mais recente',
}

const ICONS: Readonly<Record<string, LucideIcon>> = {
  'create-asset': Box, 'create-service': Box, 'create-risk': ShieldAlert, 'start-assessment': ClipboardCheck,
  'submit-assessment': ClipboardCheck, 'invite-analyst': UserPlus, 'mark-notifications-read': Bell, 'open-page': ArrowUpRight,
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
export function ActionCard({ conversationId, action, canAct, client, autoOpen = false }: {
  conversationId: string
  action: ProposedAction
  canAct: boolean
  client?: CardClient
  /** The reply just arrived: a card that only shows a page opens it beside the chat by itself (it changes nothing). */
  autoOpen?: boolean
}) {
  const { api, organization } = useHost()
  const navigate = useNavigate()
  const { pathname } = useLocation()
  const reportOrganization = useActionResult()
  const reportPortfolio = usePortfolioActionResult()
  const report = client ? reportPortfolio : reportOrganization
  const continueAfter = useContinuation()
  const openBeside = useOpenBeside()
  const queries = useQueryClient()
  const [local, setLocal] = useState<ProposedAction['state'] | null>(null)
  const [values, setValues] = useState<Readonly<Record<string, string>>>({})
  const [edited, setEdited] = useState<Readonly<Record<string, string>>>({})
  const [touched, setTouched] = useState(false)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [notice, setNotice] = useState<string | null>(null)
  const baseId = useId()

  const state = local ?? action.state
  const form = action.fields ?? []
  /** Whether the core recorded the outcome: the assistant goes on only from a result it holds. */
  const finish = async (outcome: ActionOutcome): Promise<boolean> => {
    let recorded = true
    try {
      const params = outcome === 'executed' && form.length > 0 ? fieldValues(edited, form) : undefined
      await report.mutateAsync({ id: conversationId, actionId: action.id, outcome, params })
    } catch (e) {
      // The operation itself is already done (or refused): the card still shows it.
      recorded = false
      if (client) setNotice(reportFailure(e))
    }
    setLocal(outcome)
    return recorded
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
      let created: unknown
      if (action.kind === 'navigate') {
        if (!action.route) throw new Error('Sem destino')
        const page = validPaneRoute(action.route.replace(/^\/+/, ''))
        if (client) navigate(`/portfolio/${client.id}/${action.route.replace(/^\/+/, '')}`)
        // Beside the chat when the chat can show it: the conversation stays where it is.
        else if (organization && page && openBeside) openBeside(page)
        else if (organization) navigate(areaPath(pathname, organization.slug, action.route))
        else throw new Error('Sem destino')
      } else {
        const request = action.request
        if (!request) throw new Error('Sem pedido')
        const typed = Object.fromEntries(personal.map((p) => [p.name, values[p.name].trim()]))
        const init: RequestInit = {
          method: request.method,
          headers: { 'Content-Type': 'application/json' },
          // The form is the whole truth for its own fields: a cleared optional value must not come back from the body.
          body: JSON.stringify({
            ...Object.fromEntries(Object.entries(request.body ?? {}).filter(([key]) => !form.some((field) => field.name === key))),
            ...fieldValues(edited, form),
            ...typed,
          }),
        }
        // A portfolio card runs for the client it names, for this one call only.
        created = await api(request.path, client ? withTenant(init, client.id) : init)
      }
      const recorded = await finish('executed')
      // What was just made is shown at once, beside the chat, from fresh data: the list proves it exists.
      // In the floating chat the card keeps its «Ver ao lado»: opening it there would leave the conversation mid-way.
      if (action.kind !== 'navigate' && !client && organization && openBeside && /\/assistant(\/|$)/.test(pathname)) {
        const result = validPaneRoute(action.resultRoute?.replace(/^\/+/, '') ?? null)
        if (result) {
          await queries.invalidateQueries()
          openBeside(result)
        }
      }
      // Only the id of the record the endpoint created leaves the response: the core builds the rest itself.
      if (recorded && !client && action.canContinue) continueAfter?.({ conversationId, actionId: action.id, recordId: createdRecordId(created) })
    } catch (e) {
      // Not reported yet: the core's states are final (409), so reporting `failed` here would make a retry that
      // works impossible to record. The card stays open with the error; `failed` is reported if the person gives up.
      setError(errorMessage(e))
    } finally {
      setBusy(false)
    }
  }

  // Showing a page is not an operation: no confirmation is asked, the page just opens (once per card), beside the chat
  // when the chat can show it, otherwise by going to it.
  const opened = useRef(false)
  const showsPage = action.kind === 'navigate' && !!action.route && (!!client || !!organization)
  const beside = showsPage && !client && !!openBeside && validPaneRoute(action.route?.replace(/^\/+/, '') ?? null) !== null
  useEffect(() => {
    if (!autoOpen || !canAct || !showsPage || state !== 'pending' || opened.current) return
    opened.current = true
    void confirm()
  }, [autoOpen, canAct, showsPage, state])

  const dismiss = async () => {
    setBusy(true)
    await finish(error ? 'failed' : 'dismissed')
    setBusy(false)
  }

  const Icon = ICONS[action.actionId] ?? FileText
  const label = `Operação proposta: ${client ? `${client.name}: ` : ''}${action.title}`
  if (state !== 'pending') {
    const done = state === 'executed'
    return (
      <section aria-label={label} className="flex w-full max-w-[460px] items-center gap-3 self-start rounded-[14px] border border-line-soft bg-paper px-4 py-3">
        <span className={`grid size-7 flex-none place-items-center rounded-full ${done ? 'bg-signal-soft text-brand' : 'bg-paper-soft text-muted'}`}>
          {done ? <Check className="size-4" aria-hidden /> : <CircleAlert className="size-4" aria-hidden />}
        </span>
        <div className="min-w-0 flex-1">
          <p className="text-sm font-extrabold">{client ? `${client.name}: ` : ''}{action.title}</p>
          <p className="flex flex-wrap gap-x-1.5 text-[0.75rem] text-muted">
            <span>{STATE_LABEL[state]}</span>
            {done && (action.details ?? []).map((d) => <span key={d.label} className="break-all before:mr-1.5 before:content-['·']">{d.value}</span>)}
          </p>
          {state === 'failed' && <p className="text-[0.75rem] text-muted">Pode pedir de novo ao assistente.</p>}
          {notice && <p role="status" className="text-[0.75rem] text-muted">{notice}</p>}
        </div>
        {done && action.resultRoute && !client && organization && openBeside && validPaneRoute(action.resultRoute.replace(/^\/+/, '')) && (
          <button type="button" onClick={() => openBeside(validPaneRoute(action.resultRoute!.replace(/^\/+/, ''))!)} aria-label="Ver ao lado do chat"
            className="flex flex-none cursor-pointer items-center gap-1 text-[0.8125rem] font-extrabold text-brand hover:underline">
            Ver ao lado
          </button>
        )}
        {done && action.resultRoute && (client || organization) && (
          <Link to={client ? `/portfolio/${client.id}/${action.resultRoute.replace(/^\/+/, '')}` : areaPath(pathname, organization!.slug, action.resultRoute)} aria-label="Abrir a página"
            className="flex flex-none items-center gap-1 text-[0.8125rem] font-extrabold text-brand hover:underline">
            Abrir <ArrowUpRight className="size-4" aria-hidden />
          </Link>
        )}
      </section>
    )
  }

  if (autoOpen && showsPage && canAct && !error) {
    return <p role="status" className="step-in self-start text-[0.8125rem] font-semibold text-ink-soft">A abrir «{action.title}»{beside ? ' ao lado do chat' : ''}…</p>
  }

  const button = 'min-h-11 cursor-pointer rounded-[10px] px-3 text-sm font-extrabold disabled:cursor-default disabled:opacity-60'
  return (
    <section aria-label={label} className="card-arrive w-full max-w-[460px] self-start overflow-hidden rounded-[14px] border-[1.5px] border-brand bg-paper shadow-[0_8px_24px_rgb(var(--shadow-rgb)/0.07)]">
      <header className="flex items-center gap-2.5 bg-brand px-4.5 py-2.5 text-white">
        <Icon className="size-4 flex-none" aria-hidden />
        <span className="text-sm font-extrabold">{client && <span data-testid="card-client" className="mr-1.5 rounded-full bg-white/20 px-2 py-0.5 text-[0.75rem]">{client.name}</span>}{action.title}</span>
        <span className="ml-auto flex-none text-[0.6875rem] font-semibold opacity-80">Proposta pela IA</span>
      </header>
      <div className="flex flex-col gap-3 px-4.5 pb-4 pt-3.5">
        {form.length > 0 && canAct ? (
          <>
            {/* What the form does not hold: the record a change is about. */}
            <Details details={(action.details ?? []).filter((d) => !form.some((field) => field.label === d.label))} />
            <ActionFields fields={form} values={edited} showErrors={touched} disabled={busy}
              onChange={(name, value) => setEdited((v) => ({ ...v, [name]: value }))} />
          </>
        ) : (
          <>
            <p className="text-sm leading-normal">{action.summary}</p>
            <Details details={action.details ?? []} />
          </>
        )}
        {canAct && personal.map(({ name: p, label: personalLabel }) => {
          const id = `${baseId}-${p}`
          const invalid = touched && !values[p]?.trim()
          return (
            <div key={p} className="flex flex-col">
              <label htmlFor={id} className={FIELD_LABEL}>{personalLabel}</label>
              <input
                id={id}
                type={p === 'email' ? 'email' : 'text'}
                value={values[p] ?? ''}
                onChange={(e) => setValues((v) => ({ ...v, [p]: e.target.value }))}
                aria-invalid={invalid || undefined}
                aria-describedby={invalid ? `${id}-err` : undefined}
                disabled={busy}
                className={fieldControl(invalid, !values[p]?.trim())}
              />
              {invalid && <span id={`${id}-err`} role="alert" className="mt-1 text-[0.75rem] font-semibold text-danger">Preencha este campo.</span>}
            </div>
          )
        })}
        {error && <p role="alert" className="text-[0.8125rem] font-semibold text-danger">{error}</p>}
        {canAct && (
          <div className="grid grid-cols-[1fr_1.3fr] gap-2.5 pt-1">
            <button type="button" disabled={busy} onClick={() => void dismiss()} aria-label={`Descartar: ${action.title}`}
              className={`${button} bg-paper-soft text-ink-soft hover:bg-paper-deep`}>Descartar</button>
            <button type="button" disabled={busy} onClick={() => void confirm()} aria-label={`Confirmar: ${action.title}`}
              className={`${button} bg-brand text-white hover:bg-brand-deep`}>{action.title}</button>
          </div>
        )}
      </div>
    </section>
  )
}
