import { useState } from 'react'
import { Sparkles, X } from 'lucide-react'
import type { AssistantAnswer } from './Assistant'
import { AIBadge } from './Badge'
import { Button } from './Button'
import { cn } from './cn'
import { Markdown } from './Markdown'

const FAILED = 'Não foi possível obter uma resposta agora. Tente de novo dentro de instantes.'
const NOT_ANSWERED = 'Não foi possível responder a isto com os dados que a plataforma tem.'

/**
 * AI where the work is, not only in the chat: a button on an ordinary page that asks the assistant one fixed
 * question about what the page shows (`question`, written by the page, never typed here) and shows the answer under
 * it. Labelled AI-generated, with its sources, never stored, and it changes nothing: the page's own figures stay the
 * Compliance Engine's and the decision stays with the person. Presentational: the host page passes `onAsk`
 * (`POST /api/ai/assistant/ask`), and a page whose person may not ask simply does not render it.
 */
export function InlineAi({ label, question, onAsk, className }: {
  label: string
  question: string
  onAsk: (question: string) => Promise<AssistantAnswer>
  className?: string
}) {
  const [answer, setAnswer] = useState<AssistantAnswer | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [asking, setAsking] = useState(false)

  const ask = async () => {
    if (asking) return
    setAsking(true)
    setError(null)
    try {
      setAnswer(await onAsk(question))
    } catch (failure) {
      setAnswer(null)
      setError(failure instanceof Error && failure.message ? failure.message : FAILED)
    } finally {
      setAsking(false)
    }
  }

  return (
    <div className={cn('inline-ai', className)}>
      {!answer && !error && !asking && (
        <button type="button" className="inline-ai-trigger" onClick={ask}>
          <Sparkles className="size-4" aria-hidden />{label}
        </button>
      )}
      {error && (
        <div role="alert" className="flex flex-wrap items-center gap-3 text-[0.8125rem] font-semibold text-danger">
          <span>{error}</span>
          <Button variant="secondary" size="sm" onClick={ask}>Tentar de novo</Button>
        </div>
      )}
      {/* Mounted from the start: a live region that appears with its content is often not announced. */}
      <section aria-live="polite" aria-busy={asking} role="status">
        {asking && (
          <p className="inline-ai-busy">
            <Sparkles className="size-4" aria-hidden /><span className="inline-ai-shimmer">A ler os dados da organização…</span>
          </p>
        )}
        {answer && (
          <div className="inline-ai-panel">
            <div className="flex items-center justify-between gap-3">
              <AIBadge kind="info" />
              <button type="button" className="inline-ai-close" aria-label="Fechar" onClick={() => setAnswer(null)}>
                <X className="size-4" aria-hidden />
              </button>
            </div>
            {answer.notAnswered
              ? <p className="text-[0.9375rem] text-ink-soft">{NOT_ANSWERED}</p>
              : <div className="inline-ai-body"><Markdown text={answer.text} /></div>}
            <Sources sources={answer.sources} />
            <p className="text-[0.75rem] text-muted">Gerado por IA a partir dos dados da organização. Não altera nada: a decisão é sua.</p>
          </div>
        )}
      </section>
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
