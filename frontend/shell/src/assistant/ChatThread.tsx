import { Info } from 'lucide-react'
import { useEffect, useId, useLayoutEffect, useRef, useState, type CSSProperties, type ReactNode } from 'react'
import { useHost } from '@alinha/plugin-sdk'
import { cn } from '@alinha/ui'
import { MAX_MESSAGE_LENGTH, type Conversation, type PolicyDraftBody, type ReviewBody } from './api'
import { AssistantMark } from './AssistantMark'
import { Composer, SuggestionButton } from './Composer'
import { cardsOf, LandingCards } from './LandingCards'
import { Failure } from './useAssistantChat'
import { MessageItem, UserBubble } from './MessageItem'
import { ContinuationProvider, type ContinueRequest } from './continuation'
import { HandoffBanner } from './Handoff'
import { PolicyDraftForm, PolicyPending } from './PolicyDraft'
import { HandoffPanel, ReviewBanner, ReviewPanel } from './ReviewPanel'
import type { Suggestion } from './suggestions'
import { Progress, Typing } from './Progress'
import type { Stage } from './stream'
import { useFreshReplies } from './reveal'
import { useClearTyping, useOthersTyping, useTypingPing, visibleTyping } from './typing'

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
  /** The portfolio assistant (ADR 0028, 0030): no hand off, no rating; its cards name the client. */
  portfolio?: boolean
  /** A subtle line of information under the composer. */
  note?: string
}

const HINT = 'Não escreva dados pessoais (nomes, contactos, números de identificação).'

const PORTFOLIO_PLACEHOLDER = 'Pergunte sobre os clientes ou peça algo para uma empresa…'

const PLACEHOLDER = {
  page: 'Registe um ativo, crie um rascunho ou pergunte sobre a NIS2…',
  compact: 'Pergunte ou peça-me algo…',
}

const HANDOFF_QUESTION = 'Passar a conversa à equipa? O assistente fica em pausa até a equipa a devolver.'
const LINK_BUTTON = 'font-semibold text-brand underline-offset-2 hover:underline disabled:opacity-50'

const COLUMN = 'mx-auto w-full max-w-[720px]'

/** An empty conversation: who is asking and what the assistant takes. The composer and the suggestions follow. */
function Welcome({ layout, greeting }: { layout: ChatThreadProps['layout']; greeting: string }) {
  const firstName = useHost().user?.name.trim().split(/\s+/)[0]
  return (
    <div className="flex flex-col items-center gap-1.5 pb-4 text-center">
      <div className="rise-in" style={{ '--i': 0 } as CSSProperties}><AssistantMark size="lg" /></div>
      <h2 style={{ '--i': 1 } as CSSProperties} className={cn('rise-in mt-3 font-extrabold title-tight', layout === 'page' ? 'text-[2.125rem] max-md:text-[1.5rem]' : 'text-[1.125rem]')}>
        <span className="gradient-text">{firstName ? `Olá, ${firstName}.` : 'Olá.'}</span> Em que posso ajudar?
      </h2>
      <p style={{ '--i': 2 } as CSSProperties} className="rise-in max-w-[560px] text-[0.9375rem] text-ink">{greeting}</p>
    </div>
  )
}

export function ChatThread(props: ChatThreadProps) {
  const { conversation, layout, canReview, suggestions, greeting, draft, onDraftChange, onSend, onPolicyDraft, onStartPolicy, onApprove, startingPolicy, onReply, onHandback, onHandoff, pendingText, stage, done = [], failure, onContinue, portfolio = false, note } = props
  const listRef = useRef<HTMLDivElement>(null)
  const inputRef = useRef<HTMLTextAreaElement>(null)
  const rootRef = useRef<HTMLDivElement>(null)

  // The shell sizes the chat to its content, so the aurora is told how far down the viewport goes (CSS var, no re-render).
  useLayoutEffect(() => {
    const el = rootRef.current
    if (!el) return
    const measure = () => el.style.setProperty('--chat-top', `${Math.max(0, Math.round(el.getBoundingClientRect().top))}px`)
    measure()
    window.addEventListener('resize', measure)
    const observer = typeof ResizeObserver === 'undefined' ? null : new ResizeObserver(measure)
    observer?.observe(el)
    return () => { window.removeEventListener('resize', measure); observer?.disconnect() }
  }, [])
  const hintId = useId()
  const messages = conversation?.messages ?? []
  const pingTyping = useTypingPing(conversation?.id)
  const clearTyping = useClearTyping(conversation?.id)
  const [confirmingHandoff, setConfirmingHandoff] = useState(false)
  const [handoffError, setHandoffError] = useState<unknown>(null)
  const [handingOff, setHandingOff] = useState(false)
  const freshReplies = useFreshReplies(conversation, pendingText !== null, true)
  const reviewing = canReview && conversation !== undefined && !conversation.mine
  const awaiting = conversation?.status === 'awaiting_review'
  const handedOff = conversation?.status === 'handed_off'
  const withTeam = handedOff && conversation?.handoff?.active === true
  const busy = pendingText !== null
  const working = busy || (stage ?? null) !== null
  // Only a conversation a consultant could be in is read: the team has it, it waits for review, it is not the person's own.
  const shared = conversation !== undefined && (handedOff || awaiting || !conversation.mine || busy)
  const othersTyping = useOthersTyping(conversation?.id, shared)
  // Someone else's typing, never the owner's own assistant (their progress shows) nor their own pending question.
  const whoElse = busy ? undefined : visibleTyping(othersTyping, conversation?.mine === true && !canReview)[0]
  // A consultant never writes to themselves; while one is in the thread, the thread is the way to them.
  const offersTeam = !portfolio && !canReview && !withTeam && conversation?.mine === true && messages.length > 0
  const isEmpty = messages.length === 0 && !busy
  const policy = conversation?.kind === 'policy_draft'
  // A guided draft asks its questions first; once they are answered the reply is held for the consultant.
  const drafting = policy && conversation.mine && !reviewing && messages.length === 0
  const policyHeld = policy && conversation.mine && awaiting && messages.length > 0

  useEffect(() => {
    const el = listRef.current
    if (!el) return
    const calm = window.matchMedia?.('(prefers-reduced-motion: reduce)').matches !== false
    if (calm || typeof el.scrollTo !== 'function') el.scrollTop = el.scrollHeight
    else el.scrollTo({ top: el.scrollHeight, behavior: 'smooth' })
  }, [messages.length, pendingText])

  // On the page, arriving leaves the focus on the title (RouteAnnouncer): only changing conversation moves it here.
  const shownId = useRef(conversation?.id)
  useEffect(() => {
    if (layout !== 'page' || shownId.current !== conversation?.id) inputRef.current?.focus()
    shownId.current = conversation?.id
  }, [conversation?.id, layout])

  const submit = () => {
    if (!draft.trim() || busy) return
    clearTyping()
    onSend(draft)
  }

  const handOff = async () => {
    setHandingOff(true)
    setHandoffError(null)
    try {
      await onHandoff()
      setConfirmingHandoff(false)
    } catch (error) {
      setHandoffError(error)
    } finally {
      setHandingOff(false)
    }
  }

  const welcoming = isEmpty && !reviewing && !drafting && !policy
  const composing = !reviewing && !drafting
  const disabledFor = (suggestion: Suggestion) => busy || (suggestion.policy === true && startingPolicy)
  const pick = (suggestion: Suggestion) => (suggestion.policy ? onStartPolicy() : onSend(suggestion.label, suggestion))
  const side = layout === 'page' ? 'px-6 max-md:px-4' : 'px-3.5'

  return (
    <ContinuationProvider value={onContinue ?? null}>
      <div ref={rootRef} data-layout={layout} className="group/thread @container relative isolate flex min-h-0 min-w-0 flex-1 flex-col bg-paper">
        {/* Decorative, behind the thread: it drifts, and works harder while the assistant does (CSS only). */}
        <div aria-hidden data-testid="aurora" data-busy={working} data-welcome={welcoming} className="aurora"><i /><i /><i /><i /><b /><b /><b /><b /><b /></div>
        {welcoming && layout === 'page' && <LandingCards suggestions={cardsOf(suggestions)} disabledFor={disabledFor} onPick={pick} />}
        {reviewing && <ReviewBanner awaiting={awaiting} handedOff={handedOff} />}
        {!reviewing && withTeam && <HandoffBanner />}
        {/* Welcoming, this and the suggestions share the free height, so the composer sits in the middle. */}
        <div ref={listRef} role="log" aria-live="polite" aria-label="Mensagens"
          className={cn('flex min-h-0 flex-col overflow-y-auto', side, welcoming ? 'flex-[1_1_auto]' : 'flex-1')}>
          {/* Anchored to the bottom: a short conversation sits by the composer. `mt-auto` still lets a long one scroll. */}
          <div className={cn(COLUMN, 'mt-auto flex flex-col gap-[18px]', welcoming ? 'pt-4' : 'py-4')}>
            {welcoming && <Welcome layout={layout} greeting={greeting} />}
            {conversation && messages.map((m) => <MessageItem key={m.id} message={m} conversation={conversation} portfolio={portfolio} reveal={freshReplies.has(m.id)} />)}
            {drafting && <PolicyDraftForm key={conversation.id} onSubmit={onPolicyDraft} />}
            {policyHeld && <PolicyPending />}
            {pendingText && <UserBubble text={pendingText} />}
            {busy && <Progress stage={stage} done={done} />}
            {whoElse && <Typing who={whoElse} />}
          </div>
        </div>

        <div className={cn('flex flex-col', side)}>
          <div className={cn(COLUMN, 'flex flex-col gap-2', welcoming && 'rise-in')} style={welcoming ? ({ '--i': 3 } as CSSProperties) : undefined}>
            {failure ?? (handoffError !== null && <Failure error={handoffError} />)}
            {reviewing ? (
              handedOff && conversation
                ? <HandoffPanel key={conversation.id} conversationId={conversation.id} onTyping={pingTyping} onReply={onReply} onHandback={onHandback} />
                : awaiting && conversation
                  ? <ReviewPanel key={conversation.updatedAt} conversation={conversation} onApprove={onApprove} onTyping={pingTyping} />
                  : null
            ) : composing && (
              <Composer ref={inputRef} draft={draft} onDraftChange={onDraftChange} onSubmit={submit} busy={busy}
                placeholder={portfolio ? PORTFOLIO_PLACEHOLDER : PLACEHOLDER[layout]} describedBy={hintId} suggestions={suggestions} disabledFor={disabledFor} onPick={pick} onTyping={pingTyping} />
            )}
          </div>
        </div>

        {welcoming && (
          <div className={cn('flex min-h-0 flex-[1_1_auto] flex-col overflow-y-auto pt-4', side, layout === 'page' && 'md:pb-[70px]')}>
            <div className={cn(COLUMN, 'grid gap-2.5', layout === 'page' && 'sm:grid-cols-2 @[1150px]:flex @[1150px]:flex-wrap @[1150px]:justify-center')}>
              {suggestions.map((s) => (
                <div key={s.label} style={{ '--i': 4 + suggestions.indexOf(s) } as CSSProperties}
                  className={cn('rise-in flex', layout === 'page' && (cardsOf(suggestions).includes(s) ? '@[1150px]:hidden' : '@[1150px]:w-auto'))}>
                  <SuggestionButton suggestion={s} disabled={disabledFor(s)} onPick={pick}
                    className={cn('w-full @[1150px]:w-auto rounded-[14px] border border-line-soft bg-paper/70 px-4 text-[0.8125rem]', layout === 'page' ? 'min-h-[47px] py-3' : 'min-h-11 py-2')} />
                </div>
              ))}
            </div>
          </div>
        )}

        {/* The AI Act label of every reply in the thread; the personal data hint shows while writing. */}
        <div className={cn('flex flex-col items-center pb-1 pt-2.5 text-center text-[0.75rem] text-ink', side)}>
          {note && (
            <p className="mb-1 flex items-center justify-center gap-1.5">
              <Info className="size-3.5 flex-none" aria-hidden />{note}
            </p>
          )}
          <p className="flex flex-wrap items-center justify-center gap-x-1.5">
            <span>Respostas geradas por IA, podem ter erros.</span>
            {composing && offersTeam && (
              <>
                <span aria-hidden className={cn('max-sm:hidden', layout === 'compact' && 'hidden')}>·</span>
                {confirmingHandoff ? (
                  <span role="group" aria-label="Confirmar" className="flex flex-wrap items-center justify-center gap-x-2">
                    <span>{HANDOFF_QUESTION}</span>
                    <button type="button" onClick={() => void handOff()} disabled={busy || handingOff} className={LINK_BUTTON}>Passar à equipa</button>
                    <button type="button" onClick={() => setConfirmingHandoff(false)} disabled={handingOff} className={LINK_BUTTON}>Cancelar</button>
                  </span>
                ) : (
                  <button type="button" onClick={() => setConfirmingHandoff(true)} disabled={busy} className={LINK_BUTTON}>
                    Falar com a equipa de consultoria
                  </button>
                )}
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
