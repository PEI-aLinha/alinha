import { useState, type FormEvent } from 'react'
import { AIBadge } from './Badge'
import { Markdown } from './Markdown'
import { Button } from './Button'
import { buttonClass } from './buttonClass'
import { cn } from './cn'
import { Drawer } from './Dialogs'
import { TextArea } from './Field'
import { useToast } from './Toast'

/** What `POST /api/ai/assistant/ask` answers (contracts/openapi/alinha.yaml, `AssistantAnswer`). */
export type AssistantAnswer = {
  text: string
  /** The legislation excerpts the answer cites. Empty when `notAnswered`. */
  sources: string[]
  notAnswered: boolean
  aiGenerated: true
  generatedAt: string
  /** Who to ask when the person wants more; null when neither the organization nor the platform has an address. */
  consultantEmail: string | null
}

export type LegalAssistantProps = {
  /** Asks the backend. The host page wires it to `POST /api/ai/assistant/ask`, with the tenant from its session. */
  onAsk: (question: string) => Promise<AssistantAnswer>
}

const MAX_QUESTION = 1000
const FAILED = 'Não foi possível obter uma resposta agora. Tente de novo dentro de instantes.'

/**
 * The legal assistant (FR21): a free-form question answered from the platform's reference legislation, in plain
 * European Portuguese, labelled AI-generated and listing its sources. Presentational: the host page passes `onAsk`
 * and the panel makes no request of its own.
 */
export function LegalAssistant({ onAsk }: LegalAssistantProps) {
  const [open, setOpen] = useState(false)
  const [question, setQuestion] = useState('')
  const [answer, setAnswer] = useState<AssistantAnswer | null>(null)
  // The question the answer belongs to: the box may change (or be emptied) before the person asks the consultant.
  const [asked, setAsked] = useState('')
  const [error, setError] = useState<string | null>(null)
  const [asking, setAsking] = useState(false)
  const text = question.trim()

  const submit = async (event: FormEvent) => {
    event.preventDefault()
    if (!text || asking) return
    setAsking(true)
    setError(null)
    setAnswer(null)
    try {
      setAnswer(await onAsk(text))
      setAsked(text)
    } catch (failure) {
      // The host page maps the API's problem detail to a Portuguese message; anything else gets the generic one.
      setError(failure instanceof Error && failure.message ? failure.message : FAILED)
    } finally {
      setAsking(false)
    }
  }

  return (
    <>
      <Button variant="secondary" onClick={() => setOpen(true)}>Perguntar ao assistente</Button>
      <Drawer
        open={open}
        onOpenChange={setOpen}
        title="Assistente legal"
        description="Pergunte o que quiser sobre a legislação aplicável. As respostas são geradas por IA a partir da legislação de referência da plataforma e não ficam guardadas."
      >
        <form onSubmit={submit} className="flex flex-col gap-4">
          <div className="flex flex-col gap-1.5">
            <label htmlFor="assistant-question" className="text-[0.8125rem] font-semibold text-ink-soft">A sua pergunta</label>
            <TextArea
              id="assistant-question"
              rows={3}
              maxLength={MAX_QUESTION}
              value={question}
              onChange={(event) => setQuestion(event.target.value)}
              placeholder="Por exemplo: quem tem de notificar um incidente e em quanto tempo?"
            />
            <p className="self-end text-[0.75rem] text-muted">{question.length}/{MAX_QUESTION}</p>
            <p className="text-[0.75rem] text-muted">Não escreva dados pessoais (nomes, contactos, números de identificação).</p>
          </div>
          <div className="flex justify-end">
            <Button type="submit" disabled={!text || asking} loading={asking}>Enviar</Button>
          </div>
        </form>

        {error && <p role="alert" className="mt-4 text-[0.8125rem] font-semibold text-danger">{error}</p>}

        {/* Mounted empty from the start: a live region that appears with its content is often not announced. */}
        <section
          aria-live="polite"
          className={answer ? 'mt-5 flex flex-col gap-3 rounded-[14px] border border-line-soft bg-paper-soft p-4' : undefined}
        >
          {answer && (
            <>
              <AIBadge kind="info" />
              <div className="text-[0.9375rem] leading-relaxed"><Markdown text={answer.text} /></div>
              <AnswerSources sources={answer.sources} />
              <AskConsultant email={answer.consultantEmail} question={asked} />
            </>
          )}
        </section>
      </Drawer>
    </>
  )
}

/** The person's own email client: the question goes in the body, as they wrote it. */
const mailto = (email: string, question: string) =>
  `mailto:${email}?subject=${encodeURIComponent('Questão para a equipa de consultoria')}&body=${encodeURIComponent(question)}`

/** A section of the organization's own data an answer used (ADR 0017). */
export interface AnswerOrganizationSource {
  id: string
  label: string
}

/**
 * The legislation excerpts an assistant answer cites (RNF14), and the organization's own data it used, shown apart
 * so nobody takes a fact about the company for the law. Nothing when it cites none.
 */
export function AnswerSources({
  sources,
  organizationSources = [],
}: {
  sources: readonly string[]
  organizationSources?: readonly AnswerOrganizationSource[]
}) {
  if (sources.length === 0 && organizationSources.length === 0) return null
  return (
    <div className="flex flex-col gap-1">
      <p className="text-[0.8125rem] font-semibold text-ink-soft">Fontes</p>
      <ul aria-label="Fontes da resposta" className="list-disc pl-5 text-[0.8125rem] text-ink-soft">
        {sources.map((source) => <li key={source}>{source}</li>)}
        {organizationSources.map((source) => (
          <li key={source.id} data-kind="organization">
            <span className="font-semibold">Dados da organização:</span> {source.label}
          </li>
        ))}
      </ul>
    </div>
  )
}

/**
 * The one way to the consultant (FR21, ADR 0021): an email with the question, or, without an address, the question
 * copied for the person to send. Nothing when there is neither.
 */
export function AskConsultant({ email, question, variant = 'secondary' }: {
  email: string | null
  question: string
  /** `link`: inside a line of text. */
  variant?: 'secondary' | 'link'
}) {
  const toast = useToast()
  // Without a consultant address there is nothing to address the email to: hand the question over instead.
  const copy = async () => {
    try {
      await navigator.clipboard.writeText(question)
      toast.show('Pergunta copiada. Envie-a à equipa de consultoria.', 'info')
    } catch {
      toast.show('Não foi possível copiar a pergunta. Copie-a à mão.', 'error')
    }
  }
  if (!email && !question) return null
  const look = variant === 'link' ? 'self-center text-[0.75rem] whitespace-normal' : 'self-start'
  return email
    ? <a className={cn(buttonClass({ variant, size: 'sm' }), look)} href={mailto(email, question)}>{CONSULTANT_LABEL}</a>
    : <Button variant={variant} size="sm" className={look} onClick={copy}>{CONSULTANT_LABEL}</Button>
}

const CONSULTANT_LABEL = 'Falar com a equipa de consultoria'
