import { useId, useState } from 'react'
import { Check, CornerUpLeft, Send, UserCheck } from 'lucide-react'
import { errorMessage } from '@alinha/plugin-sdk'
import { Button, TextArea, TextInput } from '@alinha/ui'
import { MAX_EDITED_LENGTH, MAX_MESSAGE_LENGTH, type Conversation, type ReviewBody } from './api'
import { SuggestReply } from './suggestReply'

interface ReviewPanelProps {
  conversation: Conversation
  onApprove: (review: ReviewBody) => Promise<unknown>
  /** The consultant is writing (each change): the caller throttles it. */
  onTyping?: () => void
}

/** A consultant on a client's conversation that waits for review: edit the held reply, then send it. */
export function ReviewPanel({ conversation, onApprove, onTyping }: ReviewPanelProps) {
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
          <TextArea id={textId} value={text} onChange={(e) => { setText(e.target.value); onTyping?.() }} rows={5} maxLength={MAX_EDITED_LENGTH} />
          <SuggestReply conversationId={conversation.id} onDraft={(draft) => setText((prev) => (prev.trim() ? `${prev.trimEnd()}\n\n${draft}` : draft))} />
        </>
      )}
      <label htmlFor={messageId} className="text-[0.75rem] font-bold text-ink-soft">Mensagem para o cliente <span className="font-normal text-muted">(opcional)</span></label>
      <TextInput id={messageId} value={message} onChange={(e) => { setMessage(e.target.value); onTyping?.() }} maxLength={MAX_MESSAGE_LENGTH} />
      {error && <p role="alert" className="text-[0.8125rem] font-semibold text-danger">{error}</p>}
      <Button type="submit" size="sm" disabled={busy || (held !== undefined && !text.trim())} icon={<Check className="size-4" aria-hidden />}>
        Aprovar e enviar ao cliente
      </Button>
    </form>
  )
}

/** A consultant in a handed off conversation: writes to the client, or gives the conversation back to the assistant. */
export function HandoffPanel({ conversationId, onReply, onHandback, onTyping }: { conversationId: string; onTyping?: () => void; onReply: (text: string) => Promise<unknown>; onHandback: () => Promise<unknown> }) {
  const [text, setText] = useState('')
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  const textId = useId()

  const run = async (action: () => Promise<unknown>, onDone?: () => void) => {
    setBusy(true)
    setError(null)
    try {
      await action()
      onDone?.()
    } catch (e) {
      setError(errorMessage(e))
    } finally {
      setBusy(false)
    }
  }

  return (
    <form noValidate aria-label="Responder ao cliente" className="flex flex-col gap-2"
      onSubmit={(e) => { e.preventDefault(); if (text.trim()) void run(() => onReply(text.trim()), () => setText('')) }}>
      <label htmlFor={textId} className="text-[0.75rem] font-bold text-ink-soft">Resposta ao cliente</label>
      <TextArea id={textId} value={text} onChange={(e) => { setText(e.target.value); onTyping?.() }} rows={3} maxLength={MAX_MESSAGE_LENGTH} />
      <SuggestReply conversationId={conversationId} onDraft={(draft) => setText((prev) => (prev.trim() ? `${prev.trimEnd()}\n\n${draft}` : draft))} />
      {error && <p role="alert" className="text-[0.8125rem] font-semibold text-danger">{error}</p>}
      <div className="flex flex-wrap items-center justify-between gap-2">
        <Button type="button" size="sm" variant="secondary" disabled={busy} onClick={() => void run(onHandback)}
          icon={<CornerUpLeft className="size-4" aria-hidden />}>Devolver ao assistente</Button>
        <Button type="submit" size="sm" disabled={busy || !text.trim()} icon={<Send className="size-4" aria-hidden />}>Enviar ao cliente</Button>
      </div>
    </form>
  )
}

export function ReviewBanner({ awaiting, handedOff = false }: { awaiting: boolean; handedOff?: boolean }) {
  return (
    <div role="note" className="flex items-start gap-2.5 border-b border-amber-200 bg-amber-50 px-4 py-2.5 text-amber-900">
      <UserCheck className="mt-0.5 size-4 flex-none" aria-hidden />
      <p className="text-[0.7813rem] leading-normal">
        <strong>Conversa de um cliente.</strong>{' '}
        {handedOff
          ? 'O cliente pediu ajuda à equipa de consultoria. Pode responder abaixo; o assistente está em pausa.'
          : awaiting
          ? 'A resposta do assistente espera a sua revisão: só chega ao cliente depois de a aprovar.'
          : 'Pode ler a conversa, mas não escrever nela.'}
      </p>
    </div>
  )
}
