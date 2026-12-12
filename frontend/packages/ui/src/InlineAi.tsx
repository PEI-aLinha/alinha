import { useState } from 'react'
import { Sparkles } from 'lucide-react'
import { AnswerSources, type AssistantAnswer } from './Assistant'
import { AIBadge } from './Badge'
import { Button } from './Button'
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
export function InlineAi({ label, question, onAsk, className, disabled = false }: {
  label: string
  question: string
  onAsk: (question: string) => Promise<AssistantAnswer>
  className?: string
  /** The button waits until the page has what it must ask (e.g. text the person is still typing). */
  disabled?: boolean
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
    <div className={className}>
      {!answer && !error && (
        <Button variant="secondary" size="sm" onClick={ask} loading={asking} disabled={asking || disabled}>
          <Sparkles className="size-4" aria-hidden />{label}
        </Button>
      )}
      {error && (
        <div role="alert" className="flex flex-wrap items-center gap-3 text-[0.8125rem] font-semibold text-danger">
          <span>{error}</span>
          <Button variant="secondary" size="sm" onClick={ask} loading={asking}>Tentar de novo</Button>
        </div>
      )}
      {/* Mounted from the start: a live region that appears with its content is often not announced. */}
      <section aria-live="polite" className={answer ? 'mt-3 flex flex-col gap-3 rounded-[14px] border border-line-soft bg-paper-soft p-4' : undefined}>
        {answer && (
          <>
            <div className="flex items-center justify-between gap-3">
              <AIBadge kind="info" />
              <Button variant="secondary" size="sm" onClick={() => setAnswer(null)}>Fechar</Button>
            </div>
            {answer.notAnswered
              ? <p className="text-[0.9375rem] text-ink-soft">{NOT_ANSWERED}</p>
              : <div className="text-[0.9375rem] leading-relaxed"><Markdown text={answer.text} /></div>}
            <AnswerSources sources={answer.sources} />
            <p className="text-[0.75rem] text-muted">Gerado por IA a partir dos dados da organização. Não altera nada: a decisão é sua.</p>
          </>
        )}
      </section>
    </div>
  )
}
