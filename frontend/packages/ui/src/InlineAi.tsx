import { useEffect, useRef, useState, type ComponentProps, type FormEvent } from 'react'
import { ArrowUp, MessageCircle, Sparkles, X } from 'lucide-react'
import type { AssistantAnswer } from './Assistant'
import { AIBadge } from './Badge'
import { Button } from './Button'
import { cn } from './cn'
import { Markdown } from './Markdown'
import { usePaneMode } from './PaneMode'
import { SmoothHeight } from './SmoothHeight'

const FAILED = 'Não foi possível obter uma resposta agora. Tente de novo dentro de instantes.'
const NOT_ANSWERED = 'Não foi possível responder a isto com os dados que a plataforma tem.'
const MAX_FOLLOW_UPS = 4
const MAX_QUESTION = 1000

interface Turn {
  /** The person's follow-up; the first turn has none, its question is the button's. */
  question?: string
  answer: AssistantAnswer
}

/**
 * AI where the work is, not only in the chat: a button on an ordinary page that asks the assistant one fixed
 * question about what the page shows (`question`, written by the page) and shows the answer under it. The person can
 * answer the AI right there (a follow-up in the same conversation) or take the conversation to the chat
 * (`onContinue`). Labelled AI-generated, with its sources, and it changes nothing: the page's own figures stay the
 * Compliance Engine's and the decision stays with the person. Presentational: the host page passes `onAsk`, and a page
 * whose person may not ask simply does not render it. `onDiscard` runs when the answer is closed, so a conversation
 * kept for follow-ups does not pile up in the assistant's history.
 *
 * Only the latest exchange is shown, as in a search: a follow-up replaces what was there (the old answer stays, dimmed,
 * until the new one arrives, so nothing jumps) and the whole block grows and shrinks smoothly (`SmoothHeight`).
 */
function InlineAiPanel({ label, question, more, onAsk, onContinue, onDiscard, className }: {
  label: string
  question: string
  /** Other fixed questions the page offers beside the first: each one is its own button, and only one is asked. */
  more?: readonly { label: string; question: string }[]
  onAsk: (question: string, conversationId?: string) => Promise<AssistantAnswer>
  /** Takes the conversation to the assistant's chat. Without it there is no «Continuar no chat». */
  onContinue?: (conversationId: string) => void
  onDiscard?: (conversationId: string) => void
  className?: string
}) {
  const [turns, setTurns] = useState<readonly Turn[]>([])
  const [error, setError] = useState<string | null>(null)
  const [asking, setAsking] = useState(false)
  const [draft, setDraft] = useState('')
  const kept = useRef<string | null>(null)
  const discard = useRef(onDiscard)
  discard.current = onDiscard

  const conversationId = turns.find((t) => t.answer.conversationId)?.answer.conversationId
  kept.current = conversationId ?? null
  // Leaving the page with the answer open is closing it.
  useEffect(() => () => { if (kept.current) discard.current?.(kept.current) }, [])

  // The question the open answer (or the one asked a moment ago) started from, so «Tentar de novo» repeats it.
  const first = useRef(question)
  const send = async (text: string, asFollowUp: boolean) => {
    if (asking) return
    if (!asFollowUp) first.current = text
    setAsking(true)
    setError(null)
    try {
      const answer = await onAsk(text, asFollowUp ? conversationId : undefined)
      setTurns((all) => [...all, asFollowUp ? { question: text, answer } : { answer }])
      setDraft('')
    } catch (failure) {
      setError(failure instanceof Error && failure.message ? failure.message : FAILED)
    } finally {
      setAsking(false)
    }
  }

  const close = () => {
    if (conversationId) onDiscard?.(conversationId)
    kept.current = null
    setTurns([])
    setError(null)
    setDraft('')
  }

  const submit = (event: FormEvent) => {
    event.preventDefault()
    const text = draft.trim()
    if (text) void send(text, true)
  }

  const open = turns.length > 0
  const followUps = turns.length - 1
  const latest = turns[turns.length - 1]
  return (
    <SmoothHeight className={cn('inline-ai', className)}>
      {!open && !asking && (more && more.length > 0 ? (
        <div className="flex flex-wrap items-center gap-2">
          {[{ label, question }, ...more].map((s) => (
            <button key={s.label} type="button" className="inline-ai-trigger" onClick={() => void send(s.question, false)}>
              <Sparkles className="size-4" aria-hidden />{s.label}
            </button>
          ))}
        </div>
      ) : (
        <button type="button" className="inline-ai-trigger" onClick={() => void send(question, false)}>
          <Sparkles className="size-4" aria-hidden />{label}
        </button>
      ))}
      {error && !open && (
        <div role="alert" className="flex flex-wrap items-center gap-3 text-[0.8125rem] font-semibold text-danger">
          <span>{error}</span>
          <Button variant="secondary" size="sm" onClick={() => void send(first.current, false)}>Tentar de novo</Button>
        </div>
      )}
      {/* Mounted from the start: a live region that appears with its content is often not announced. */}
      <section aria-live="polite" aria-busy={asking} role="status">
        {asking && !open && <div className="inline-ai-thinking"><Working /></div>}
        {open && latest && (
          <div className="inline-ai-panel" data-busy={asking}>
            <div className="flex items-center justify-between gap-3">
              <AIBadge kind="info" />
              <div className="flex items-center gap-1">
                {onContinue && conversationId && (
                  <Button variant="secondary" size="sm" icon={<MessageCircle className="size-4" aria-hidden />}
                    onClick={() => { kept.current = null; onContinue(conversationId); setTurns([]) }}>
                    Continuar no chat
                  </Button>
                )}
                <button type="button" className="inline-ai-close" aria-label="Fechar" onClick={close}>
                  <X className="size-4" aria-hidden />
                </button>
              </div>
            </div>
            {asking && <Working />}
            {/* The previous exchange stays in place, dimmed, until the next arrives: it is replaced, never stacked. */}
            <div key={turns.length} className={cn('inline-ai-turn', asking && 'inline-ai-turn-pending')} aria-hidden={asking}>
              <Answer turn={latest} />
            </div>
            {error && <p role="alert" className="text-[0.8125rem] font-semibold text-danger">{error}</p>}
            {conversationId && followUps < MAX_FOLLOW_UPS && (
              <form aria-label="Perguntar mais" onSubmit={submit} data-busy={asking}
                className="inline-ai-composer composer-glow">
                <input value={draft} onChange={(e) => setDraft(e.target.value)} maxLength={MAX_QUESTION} disabled={asking}
                  aria-label="A sua pergunta" placeholder="Perguntar mais sobre isto…" className="inline-ai-input" />
                <button type="submit" disabled={!draft.trim() || asking} aria-label="Enviar pergunta" title="Enviar" className="inline-ai-send">
                  <ArrowUp className="size-4" strokeWidth={2.2} aria-hidden />
                </button>
              </form>
            )}
            {conversationId && followUps >= MAX_FOLLOW_UPS && onContinue && (
              <p className="text-[0.8125rem] text-ink-soft">Para continuar a conversa, abra-a no chat.</p>
            )}
            <p className="text-[0.75rem] text-muted">Gerado por IA a partir dos dados da organização. Não altera nada: a decisão é sua.</p>
          </div>
        )}
      </section>
    </SmoothHeight>
  )
}

/** The assistant's own waiting look (the chat's orb and flowing text), here with a fixed line. */
function Working() {
  return (
    <p className="inline-ai-busy">
      <span aria-hidden className="ai-orb grid size-7 flex-none place-items-center">
        <Sparkles className="ai-sparkle size-[14px]" strokeWidth={2.2} />
      </span>
      <span className="shimmer-text step-in text-[0.9375rem] font-bold">A ler os dados da organização…</span>
    </p>
  )
}

function Answer({ turn }: { turn: Turn }) {
  const { answer, question } = turn
  return (
    <div className="flex flex-col gap-3">
      {question && <p className="inline-ai-ask">{question}</p>}
      {answer.notAnswered
        ? <p className="text-[0.9375rem] text-ink-soft">{NOT_ANSWERED}</p>
        : <div className="inline-ai-body"><Markdown text={answer.text} /></div>}
      <Sources sources={answer.sources} />
    </div>
  )
}

/** The sources as chips under a short label, so they read as references and not as part of the answer. */
function Sources({ sources }: { sources: readonly string[] }) {
  if (sources.length === 0) return null
  return (
    <div className="flex flex-col gap-1.5">
      <p className="text-[0.75rem] font-semibold uppercase tracking-wide text-ink-soft">Fontes</p>
      <ul aria-label="Fontes da resposta" className="inline-ai-sources">
        {sources.map((source) => <li key={source} className="inline-ai-source">{source}</li>)}
      </ul>
    </div>
  )
}

/** Beside the chat the assistant is already there: the page leaves its own AI buttons out. */
export function InlineAi(props: ComponentProps<typeof InlineAiPanel>) {
  return usePaneMode() ? null : <InlineAiPanel {...props} />
}
