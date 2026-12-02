import { useState, type FormEvent } from 'react'
import { AIBadge } from './Badge'
import { Button } from './Button'
import { buttonClass } from './buttonClass'
import { Drawer } from './Dialogs'
import { TextArea } from './Field'
import { ToastProvider, useToast } from './Toast'

/** What `POST /api/ai/assistant/ask` answers (contracts/openapi/alinha.yaml, `AssistantAnswer`). */
export type AssistantAnswer = {
  text: string
  /** The legislation excerpts the answer cites. Empty when `notAnswered`. */
  sources: string[]
  notAnswered: boolean
  aiGenerated: true
  generatedAt: string
  /** Who to ask when the person wants more; null when the platform has no address configured. */
  consultantEmail?: string | null
}

export type LegalAssistantProps = {
  /** The page the question is about. The host page sends it with the question in its own `onAsk` closure. */
  context?: { framework?: string; controlId?: string }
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
export function LegalAssistant(props: LegalAssistantProps) {
  // Own toasts (the question copied when there is no consultant address), so the panel needs nothing from the host.
  return (
    <ToastProvider>
      <Panel {...props} />
    </ToastProvider>
  )
}

function Panel({ onAsk }: LegalAssistantProps) {
  const toast = useToast()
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

  // Without a consultant address there is nothing to address the email to: hand the question over instead.
  const copy = () => {
    const copied = navigator.clipboard?.writeText(asked)
    if (!copied) {
      toast.show('Copie a pergunta e envie-a ao seu consultor.', 'info')
      return
    }
    void copied
      .then(() => toast.show('Pergunta copiada. Envie-a ao seu consultor.', 'info'))
      .catch(() => toast.show('Não foi possível copiar a pergunta. Copie-a à mão.', 'error'))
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

        {error && <p role="alert" className="mt-4 text-[0.875rem] font-semibold text-danger">{error}</p>}

        {answer && (
          <section aria-live="polite" className="mt-5 flex flex-col gap-3 rounded-[14px] border border-line-soft bg-paper-soft p-4">
            <AIBadge kind="info" />
            <p className="whitespace-pre-line text-[0.9375rem] leading-relaxed">{answer.text}</p>
            {answer.sources.length > 0 && (
              <div className="flex flex-col gap-1">
                <p className="text-[0.8125rem] font-semibold text-ink-soft">Fontes</p>
                <ul aria-label="Fontes da resposta" className="list-disc pl-5 text-[0.8125rem] text-ink-soft">
                  {answer.sources.map((source) => <li key={source}>{source}</li>)}
                </ul>
              </div>
            )}
            {answer.notAnswered && (
              <div className="flex flex-col gap-2 border-t border-line-soft pt-3">
                <p className="text-[0.875rem] text-ink-soft">Se precisar de mais ajuda, pergunte ao seu consultor.</p>
                {answer.consultantEmail
                  ? <a className={buttonClass({ variant: 'secondary', size: 'sm' })} href={mailto(answer.consultantEmail, asked)}>Perguntar ao consultor</a>
                  : <Button variant="secondary" size="sm" className="self-start" onClick={copy}>Perguntar ao consultor</Button>}
              </div>
            )}
          </section>
        )}
      </Drawer>
    </>
  )
}

/** The person's own email client: the question goes in the body, as they wrote it. */
const mailto = (email: string, question: string) =>
  `mailto:${email}?subject=${encodeURIComponent('Questão sobre a legislação')}&body=${encodeURIComponent(question)}`
