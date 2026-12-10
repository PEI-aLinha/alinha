import { useEffect, useId, useRef, type ReactNode } from 'react'
import { Send } from 'lucide-react'
import { Button, TextArea, cn } from '@alinha/ui'
import { MAX_MESSAGE_LENGTH, type Conversation, type Message, type PolicyDraftBody, type ReviewBody } from './api'
import { MessageItem, UserBubble } from './MessageItem'
import { HandoffBanner, HandoffButton } from './Handoff'
import { PolicyDraftForm, PolicyPending } from './PolicyDraft'
import { HandoffPanel, ReviewBanner, ReviewPanel } from './ReviewPanel'
import { GREETING, type Suggestion } from './suggestions'
import { STAGE_LABEL, type Stage } from './stream'

export interface ChatThreadProps {
  /** undefined: a new conversation, not saved yet. */
  conversation?: Conversation
  expanded: boolean
  consultantEmail: string | null
  canReview: boolean
  suggestions: readonly Suggestion[]
  draft: string
  onDraftChange: (text: string) => void
  onSend: (text: string, suggestion?: Suggestion) => void
  /** Sends the answers of a guided policy draft. */
  onPolicyDraft: (draft: PolicyDraftBody) => Promise<unknown>
  /** Starts the guided policy draft (a new conversation of kind `policy_draft`). */
  onStartPolicy: () => void
  onApprove: (review: ReviewBody) => Promise<unknown>
  /** The owner passes the conversation to the consultant. */
  onHandoff: () => void
  handoffBusy: boolean
  /** A consultant writes in a handed off conversation / gives it back to the assistant. */
  onReply: (text: string) => Promise<unknown>
  onHandback: () => Promise<unknown>
  /** The question being sent, shown before the server answers. */
  pendingText: string | null
  /** Where the core is with the pending question (ADR 0020), or null when there is no progress to show. */
  stage?: Stage | null
  /** Why the last send failed. */
  failure: ReactNode
}

const HINT = 'Não escreva dados pessoais (nomes, contactos, números de identificação).'

/** The question a reply answers: the user's message before it. */
function questionBefore(messages: readonly Message[], index: number): string {
  return messages.slice(0, index).filter((m) => m.role === 'user').at(-1)?.text ?? ''
}

function Greeting() {
  return (
    <div className="max-w-[85%] self-start whitespace-pre-wrap rounded-[16px_16px_16px_4px] border border-brand-soft bg-paper px-3.5 py-2.5 text-[0.9375rem] leading-normal">
      {GREETING}
    </div>
  )
}

/** Under the pending bubble: what the core is doing now. Polite, so a screen reader hears it without being interrupted. */
function StatusLine({ stage }: { stage: Stage }) {
  return <p aria-live="polite" className="self-start px-1 text-[0.8125rem] font-semibold text-muted">{STAGE_LABEL[stage]}</p>
}

function Typing() {
  return (
    <div role="status" aria-label="O assistente está a escrever" className="flex gap-1.5 self-start rounded-[16px_16px_16px_4px] border border-brand-soft bg-paper px-4 py-3.5">
      {[0, 150, 300].map((d) => (
        <span key={d} style={{ animationDelay: `${d}ms` }} className="size-[7px] animate-bounce rounded-full bg-muted motion-reduce:animate-none" />
      ))}
    </div>
  )
}

export function ChatThread(props: ChatThreadProps) {
  const { conversation, expanded, consultantEmail, canReview, suggestions, draft, onDraftChange, onSend, onPolicyDraft, onStartPolicy, onApprove, onHandoff, handoffBusy, onReply, onHandback, pendingText, stage, failure } = props
  const listRef = useRef<HTMLDivElement>(null)
  const inputRef = useRef<HTMLTextAreaElement>(null)
  const hintId = useId()
  const messages = conversation?.messages ?? []
  const reviewing = canReview && conversation !== undefined && !conversation.mine
  const awaiting = conversation?.status === 'awaiting_review'
  const handedOff = conversation?.status === 'handed_off'
  const withTeam = handedOff && conversation?.handoff?.active === true
  const busy = pendingText !== null
  // A consultant never asks themselves; once handed off, the button would only repeat the banner.
  const canHandoff = !canReview && !withTeam
  const isEmpty = messages.length === 0 && !busy
  const policy = conversation?.kind === 'policy_draft'
  // A guided draft asks its questions first; once they are answered the reply is held for the consultant.
  const drafting = policy && conversation.mine && !reviewing && messages.length === 0
  const policyHeld = policy && conversation.mine && awaiting && messages.length > 0

  useEffect(() => {
    const el = listRef.current
    if (el) el.scrollTop = el.scrollHeight
  }, [messages.length, pendingText])

  useEffect(() => {
    inputRef.current?.focus()
  }, [conversation?.id])

  const submit = () => {
    if (draft.trim() && !busy) onSend(draft)
  }

  return (
    <div className="flex min-w-0 flex-1 flex-col">
      {reviewing && <ReviewBanner awaiting={awaiting} handedOff={handedOff} />}
      {!reviewing && withTeam && <HandoffBanner />}
      <div ref={listRef} role="log" aria-live="polite" aria-label="Mensagens"
        className={cn('min-h-0 flex-1 overflow-y-auto bg-paper-soft', expanded ? 'p-6 md:px-8' : 'p-[18px]')}>
        <div className="mx-auto flex w-full max-w-[760px] flex-col gap-3.5">
          {!reviewing && <Greeting />}
          {conversation && messages.map((m, i) => (
            <MessageItem key={m.id} message={m} conversation={conversation} question={questionBefore(messages, i)} consultantEmail={consultantEmail}
              canHandoff={canHandoff} onHandoff={onHandoff} handoffBusy={handoffBusy} />
          ))}
          {drafting && <PolicyDraftForm key={conversation.id} onSubmit={onPolicyDraft} />}
          {policyHeld && <PolicyPending />}
          {pendingText !== null && <UserBubble text={pendingText} />}
          {busy && !withTeam && <Typing />}
          {busy && !withTeam && stage && <StatusLine stage={stage} />}
          {isEmpty && !reviewing && !policy && (
            <div className="flex flex-wrap gap-2 pt-1">
              {suggestions.map((s) => (
                <button key={s.label} type="button" onClick={() => (s.handoff ? onHandoff() : s.policy ? onStartPolicy() : onSend(s.label, s))}
                  disabled={(s.handoff || s.policy) && handoffBusy}
                  className="min-h-11 rounded-[22px] border border-brand-soft bg-paper px-3.5 py-2 text-left text-[0.8125rem] font-bold text-brand hover:bg-paper-soft focus-visible:outline-2 focus-visible:outline-signal">
                  {s.label}
                </button>
              ))}
            </div>
          )}
        </div>
      </div>

      <footer className={cn('border-t border-brand-soft bg-paper', expanded ? 'px-6 pb-3 pt-4' : 'px-3.5 pb-2.5 pt-3')}>
        <div className="mx-auto flex w-full max-w-[760px] flex-col gap-2">
          {failure}
          {reviewing ? (
            handedOff && conversation
              ? <HandoffPanel key={conversation.id} onReply={onReply} onHandback={onHandback} />
              : awaiting && conversation
                ? <ReviewPanel key={conversation.updatedAt} conversation={conversation} onApprove={onApprove} />
                : null
          ) : drafting ? null : (
            <form noValidate aria-label="Escrever ao assistente" className="flex items-end gap-2" onSubmit={(e) => { e.preventDefault(); submit() }}>
              <TextArea
                ref={inputRef}
                rows={2}
                value={draft}
                onChange={(e) => onDraftChange(e.target.value)}
                onKeyDown={(e) => {
                  if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); submit() }
                }}
                placeholder="Pergunte ou peça-me para fazer algo…"
                aria-label="A sua pergunta"
                aria-describedby={hintId}
                maxLength={MAX_MESSAGE_LENGTH}
                className="min-w-0 flex-1 resize-none rounded-[12px] text-[0.9375rem]"
              />
              <Button type="submit" disabled={!draft.trim() || busy} aria-label="Enviar mensagem"
                className="size-[46px] flex-none !rounded-[12px] !p-0" icon={<Send className="size-[18px]" aria-hidden />}>
                <span className="sr-only">Enviar</span>
              </Button>
            </form>
          )}
          {!reviewing && !drafting && canHandoff && !isEmpty && (
            <div className="flex"><HandoffButton onHandoff={onHandoff} busy={handoffBusy} /></div>
          )}
          {!reviewing && !drafting && (
            <p id={hintId} className="flex justify-between gap-2 text-[0.6875rem] text-muted">
              <span>{HINT} As respostas de IA podem conter erros.</span>
              <span className="flex-none tabular-nums">{draft.length}/{MAX_MESSAGE_LENGTH}</span>
            </p>
          )}
        </div>
      </footer>
    </div>
  )
}
