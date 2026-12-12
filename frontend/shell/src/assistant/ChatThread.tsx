import { useEffect, useId, useRef, type ReactNode } from 'react'
import { useHost } from '@alinha/plugin-sdk'
import { cn } from '@alinha/ui'
import { MAX_MESSAGE_LENGTH, type Conversation, type PolicyDraftBody, type ReviewBody } from './api'
import { AssistantMark } from './AssistantMark'
import { Composer, SuggestionButton } from './Composer'
import { MessageItem, UserBubble } from './MessageItem'
import { ContinuationProvider, type ContinueRequest } from './continuation'
import { HandoffBanner } from './Handoff'
import { PolicyDraftForm, PolicyPending } from './PolicyDraft'
import { HandoffPanel, ReviewBanner, ReviewPanel } from './ReviewPanel'
import type { Suggestion } from './suggestions'
import { Progress, Typing } from './Progress'
import type { Stage } from './stream'
import { useOthersTyping, useTypingPing } from './typing'

export interface ChatThreadProps {
  /** The assistant goes on by itself after a confirmed card (see [ContinuationProvider]). */
  onContinue?: (request: ContinueRequest) => void
  /** undefined: a new conversation, not saved yet. */
  conversation?: Conversation
  /** `compact`: the floating panel; `page`: «Assistente». */
  layout: 'compact' | 'page'
  /** The owner asks for the consulting team: hands the conversation off (it answers in the chat). */
  onHandoff: () => Promise<unknown>
  canReview: boolean
  suggestions: readonly Suggestion[]
  /** What the assistant is for the person (their role and area), shown under the welcome. */
  greeting: string
  draft: string
  onDraftChange: (text: string) => void
  onSend: (text: string, suggestion?: Suggestion) => void
  /** Sends the answers of a guided policy draft. */
  onPolicyDraft: (draft: PolicyDraftBody) => Promise<unknown>
  /** Starts the guided policy draft (a new conversation of kind `policy_draft`). */
  onStartPolicy: () => void
  onApprove: (review: ReviewBody) => Promise<unknown>
  /** A new policy conversation is being created. */
  startingPolicy: boolean
  /** A consultant writes in a handed off conversation / gives it back to the assistant. */
  onReply: (text: string) => Promise<unknown>
  onHandback: () => Promise<unknown>
  /** The question being sent, shown before the server answers; empty while the assistant goes on by itself (no bubble). */
  pendingText: string | null
  /** Where the core is with the pending question (ADR 0020), or null when there is no progress to show. */
  stage?: Stage | null
  /** The texts of the tools already finished in this turn (ticked in the progress). */
  done?: readonly string[]
  /** Why the last send failed. */
  failure: ReactNode
}

const HINT = 'Não escreva dados pessoais (nomes, contactos, números de identificação).'

const PLACEHOLDER = {
  page: 'Registe um ativo, crie um rascunho ou pergunte sobre a NIS2…',
  compact: 'Pergunte ou peça-me algo…',
}

const COLUMN = 'mx-auto w-full max-w-[720px]'

/** An empty conversation: who is asking and what the assistant takes. The composer and the suggestions follow. */
function Welcome({ layout, greeting }: { layout: ChatThreadProps['layout']; greeting: string }) {
  const firstName = useHost().user?.name.trim().split(/\s+/)[0]
  return (
    <div className="flex flex-col items-center gap-1.5 pb-4 text-center">
      <AssistantMark size="lg" />
      <h2 className={cn('mt-3 font-extrabold title-tight', layout === 'page' ? 'text-[1.75rem] max-md:text-[1.375rem]' : 'text-[1.125rem]')}>
        {firstName ? `Olá, ${firstName}.` : 'Olá.'} Em que posso ajudar?
      </h2>
      <p className="max-w-[560px] text-[0.9375rem] text-muted">{greeting}</p>
    </div>
  )
}

export function ChatThread(props: ChatThreadProps) {
  const { conversation, layout, canReview, suggestions, greeting, draft, onDraftChange, onSend, onPolicyDraft, onStartPolicy, onApprove, startingPolicy, onReply, onHandback, onHandoff, pendingText, stage, done = [], failure, onContinue } = props
  const listRef = useRef<HTMLDivElement>(null)
  const inputRef = useRef<HTMLTextAreaElement>(null)
  const hintId = useId()
  const messages = conversation?.messages ?? []
  const pingTyping = useTypingPing(conversation?.id)
  const othersTyping = useOthersTyping(conversation?.id)
  // Someone else's typing: the assistant while it answers (a consultant watching), the team, or the client.
  const whoElse = pendingText === null ? othersTyping[0] : undefined
  const reviewing = canReview && conversation !== undefined && !conversation.mine
  const awaiting = conversation?.status === 'awaiting_review'
  const handedOff = conversation?.status === 'handed_off'
  const withTeam = handedOff && conversation?.handoff?.active === true
  const busy = pendingText !== null
  // A consultant never writes to themselves; while one is in the thread, the thread is the way to them.
  const offersTeam = !canReview && !withTeam && conversation?.mine === true && messages.length > 0
  const isEmpty = messages.length === 0 && !busy
  const policy = conversation?.kind === 'policy_draft'
  // A guided draft asks its questions first; once they are answered the reply is held for the consultant.
  const drafting = policy && conversation.mine && !reviewing && messages.length === 0
  const policyHeld = policy && conversation.mine && awaiting && messages.length > 0

  useEffect(() => {
    const el = listRef.current
    if (el) el.scrollTop = el.scrollHeight
  }, [messages.length, pendingText])

  // On the page, arriving leaves the focus on the title (RouteAnnouncer): only changing conversation moves it here.
  const shownId = useRef(conversation?.id)
  useEffect(() => {
    if (layout !== 'page' || shownId.current !== conversation?.id) inputRef.current?.focus()
    shownId.current = conversation?.id
  }, [conversation?.id, layout])

  const submit = () => {
    if (draft.trim() && !busy) onSend(draft)
  }

  const welcoming = isEmpty && !reviewing && !drafting && !policy
  const composing = !reviewing && !drafting
  const disabledFor = (suggestion: Suggestion) => busy || (suggestion.policy === true && startingPolicy)
  const pick = (suggestion: Suggestion) => (suggestion.policy ? onStartPolicy() : onSend(suggestion.label, suggestion))
  const side = layout === 'page' ? 'px-6 max-md:px-4' : 'px-3.5'

  return (
    <ContinuationProvider value={onContinue ?? null}>
      <div data-layout={layout} className="group/thread flex min-h-0 min-w-0 flex-1 flex-col bg-paper">
        {reviewing && <ReviewBanner awaiting={awaiting} handedOff={handedOff} />}
        {!reviewing && withTeam && <HandoffBanner />}
        {/* Welcoming, this and the suggestions share the free height, so the composer sits in the middle. */}
        <div ref={listRef} role="log" aria-live="polite" aria-label="Mensagens"
          className={cn('flex min-h-0 flex-col overflow-y-auto', side, welcoming ? 'flex-[1_1_auto]' : 'flex-1')}>
          {/* Anchored to the bottom: a short conversation sits by the composer. `mt-auto` still lets a long one scroll. */}
          <div className={cn(COLUMN, 'mt-auto flex flex-col gap-[18px]', welcoming ? 'pt-4' : 'py-4')}>
            {welcoming && <Welcome layout={layout} greeting={greeting} />}
            {conversation && messages.map((m) => <MessageItem key={m.id} message={m} conversation={conversation} />)}
            {drafting && <PolicyDraftForm key={conversation.id} onSubmit={onPolicyDraft} />}
            {policyHeld && <PolicyPending />}
            {pendingText && <UserBubble text={pendingText} />}
            {busy && <Typing />}
            {busy && stage && <Progress stage={stage} done={done} />}
            {whoElse && <Typing who={whoElse} />}
          </div>
        </div>

        <div className={cn('flex flex-col', side)}>
          <div className={cn(COLUMN, 'flex flex-col gap-2')}>
            {failure}
            {reviewing ? (
              handedOff && conversation
                ? <HandoffPanel key={conversation.id} conversationId={conversation.id} onTyping={pingTyping} onReply={onReply} onHandback={onHandback} />
                : awaiting && conversation
                  ? <ReviewPanel key={conversation.updatedAt} conversation={conversation} onApprove={onApprove} onTyping={pingTyping} />
                  : null
            ) : composing && (
              <Composer ref={inputRef} draft={draft} onDraftChange={onDraftChange} onSubmit={submit} busy={busy}
                placeholder={PLACEHOLDER[layout]} describedBy={hintId} suggestions={suggestions} disabledFor={disabledFor} onPick={pick} onTyping={pingTyping} />
            )}
          </div>
        </div>

        {welcoming && (
          <div className={cn('flex min-h-0 flex-[1_1_auto] flex-col overflow-y-auto pt-4', side, layout === 'page' && 'md:pb-[70px]')}>
            <div className={cn(COLUMN, 'grid gap-2.5', layout === 'page' && 'sm:grid-cols-2')}>
              {suggestions.map((s) => (
                <SuggestionButton key={s.label} suggestion={s} disabled={disabledFor(s)} onPick={pick}
                  className={cn('rounded-[14px] border border-line-soft px-4 text-[0.8125rem]', layout === 'page' ? 'min-h-[47px] py-3' : 'min-h-11 py-2')} />
              ))}
            </div>
          </div>
        )}

        {/* The AI Act label of every reply in the thread; the personal data hint shows while writing. */}
        <div className={cn('flex flex-col items-center pb-1 pt-2.5 text-center text-[0.75rem] text-muted', side)}>
          <p className="flex flex-wrap items-center justify-center gap-x-1.5">
            <span>Respostas geradas por IA, podem ter erros.</span>
            {composing && offersTeam && (
              <>
                <span aria-hidden className={cn('max-sm:hidden', layout === 'compact' && 'hidden')}>·</span>
                <button type="button" onClick={() => void onHandoff()} disabled={busy}
                  className="font-semibold text-brand underline-offset-2 hover:underline disabled:opacity-50">
                  Falar com a equipa de consultoria
                </button>
              </>
            )}
          </p>
          <div className="min-h-[18px]">
            {composing && (
              <p id={hintId} className={cn('text-[0.6875rem]', !draft && 'sr-only')}>
                {HINT} <span className="tabular-nums">{draft.length}/{MAX_MESSAGE_LENGTH}</span>
              </p>
            )}
          </div>
        </div>
      </div>
    </ContinuationProvider>
  )
}
