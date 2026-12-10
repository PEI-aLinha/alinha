import { useId, useState } from 'react'
import { Check, UserCheck } from 'lucide-react'
import { errorMessage } from '@alinha/plugin-sdk'
import { Button, TextArea, TextInput } from '@alinha/ui'
import { MAX_EDITED_LENGTH, MAX_MESSAGE_LENGTH, type Conversation, type ReviewBody } from './api'

interface ReviewPanelProps {
  conversation: Conversation
  onApprove: (review: ReviewBody) => Promise<unknown>
}

/** A consultant on a client's conversation that waits for review: edit the held reply, then send it. */
export function ReviewPanel({ conversation, onApprove }: ReviewPanelProps) {
  const held = conversation.messages.filter((m) => m.role === 'assistant' && m.heldForReview).at(-1)
  const original = held?.text ?? ''
  const [text, setText] = useState(original)
  const [message, setMessage] = useState('')
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  const textId = useId()
  const messageId = useId()

  const approve = async () => {
    setBusy(true)
    setError(null)
    const review: ReviewBody = {
      ...(held && text.trim() !== original.trim() ? { editedText: text.trim() } : {}),
      ...(message.trim() ? { message: message.trim() } : {}),
    }
    try {
      await onApprove(review)
    } catch (e) {
      setError(errorMessage(e))
    } finally {
      setBusy(false)
    }
  }

  return (
    <form noValidate aria-label="Rever a resposta" className="flex flex-col gap-2" onSubmit={(e) => { e.preventDefault(); void approve() }}>
      {held && (
        <>
          <label htmlFor={textId} className="text-[0.75rem] font-bold text-ink-soft">Resposta a enviar ao cliente</label>
          <TextArea id={textId} value={text} onChange={(e) => setText(e.target.value)} rows={5} maxLength={MAX_EDITED_LENGTH} />
        </>
      )}
      <label htmlFor={messageId} className="text-[0.75rem] font-bold text-ink-soft">Mensagem para o cliente <span className="font-normal text-muted">(opcional)</span></label>
      <TextInput id={messageId} value={message} onChange={(e) => setMessage(e.target.value)} maxLength={MAX_MESSAGE_LENGTH} />
      {error && <p role="alert" className="text-[0.8125rem] font-semibold text-danger">{error}</p>}
      <Button type="submit" size="sm" disabled={busy || (held !== undefined && !text.trim())} icon={<Check className="size-4" aria-hidden />}>
        Aprovar e enviar ao cliente
      </Button>
    </form>
  )
}

export function ReviewBanner({ awaiting }: { awaiting: boolean }) {
  return (
    <div role="note" className="flex items-start gap-2.5 border-b border-amber-200 bg-amber-50 px-4 py-2.5 text-amber-900">
      <UserCheck className="mt-0.5 size-4 flex-none" aria-hidden />
      <p className="text-[0.7813rem] leading-normal">
        <strong>Conversa de um cliente.</strong>{' '}
        {awaiting
          ? 'A resposta do assistente espera a sua revisão: só chega ao cliente depois de a aprovar.'
          : 'Pode ler a conversa, mas não escrever nela.'}
      </p>
    </div>
  )
}
