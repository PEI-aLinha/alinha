import { Clock, Info, UserCheck } from 'lucide-react'
import type { Conversation, Message, ProposedAction } from './api'
import { ActionCard, type CardClient } from './ActionCard'
import { AssistantMark } from './AssistantMark'
import { Feedback } from './Feedback'
import { cn, Markdown } from '@alinha/ui'
import { AVATAR_INDENT, AVATAR_INDENT_PAGE } from './layout'
import { SourcesList } from './SourcesList'

const ORG_CITATION = /[ \t]*\[(?:org:[a-z0-9_-]+)\]/gi

const GUIDANCE_NOTICE = 'Orientação geral — não é aconselhamento legal.'

/**
 * Leaves out the `[org:<section>]` marks of the organization's own data: the reply already lists them under «fontes»,
 * and a bracket in the middle of a sentence only confuses. Legislation citations stay as they are.
 */
export function renderCitations(text: string): string {
  return text.replace(ORG_CITATION, '')
}

const LABEL = 'text-[0.75rem] font-bold'
const BOT_BUBBLE = 'min-w-0 break-words rounded-[16px_16px_16px_4px] px-4 py-[11px] text-[0.9375rem] leading-normal'
/** The room the mark takes, for what lines up with the bubbles. */
const INDENT = AVATAR_INDENT

export function Notice({ text, inReview }: { text: string; inReview: boolean }) {
  const Icon = inReview ? Clock : Info
  return (
    <div className="flex items-start gap-2.5 rounded-[12px] border border-amber-200 bg-amber-50 px-3.5 py-3 text-amber-900">
      <Icon className="mt-0.5 size-4 flex-none" aria-hidden />
      <div className="flex flex-col gap-1">
        <span className={LABEL}>{inReview ? 'Em revisão' : 'Aviso'}</span>
        <p className="text-[0.8125rem] leading-normal">{text}</p>
      </div>
    </div>
  )
}

export function UserBubble({ text, fromClient }: { text: string; fromClient?: boolean }) {
  return (
    <div className="msg-in-user flex flex-col gap-1">
      {fromClient && <span className={`self-end text-muted ${LABEL}`}>Cliente</span>}
      <div className="max-w-[70%] self-end whitespace-pre-wrap break-words rounded-[16px_16px_4px_16px] bg-brand-soft/50 px-4 py-[11px] text-[0.9375rem] leading-normal text-ink">
        {text}
      </div>
    </div>
  )
}

interface MessageItemProps {
  message: Message
  conversation: Conversation
  /** The portfolio assistant (ADR 0028, 0030): no rating; its cards name the client they are for. */
  portfolio?: boolean
  /** The reply just arrived in this session: its text emerges (CSS only, see `.reveal-in`). */
  reveal?: boolean
}

/** A held reply stays hidden from its owner until a consultant approves it (AI drafts, humans decide). */
export const isHiddenFromOwner = (m: Message, c: Conversation) =>
  c.mine && m.role === 'assistant' && m.heldForReview && c.status === 'awaiting_review'

/** The client a portfolio card names; undefined when it does not (such a card cannot be confirmed). */
function clientOf(a: ProposedAction): CardClient | undefined {
  const { organizationId, organizationName } = a as ProposedAction & { organizationId?: string; organizationName?: string }
  return organizationId ? { id: organizationId, name: organizationName ?? '' } : undefined
}

export function MessageItem({ message: m, conversation, portfolio = false, reveal = false }: MessageItemProps) {
  if (m.role === 'notice') return <Notice text={m.text} inReview={conversation.status === 'awaiting_review'} />
  if (m.role === 'user') return <UserBubble text={m.text} fromClient={!conversation.mine} />
  if (m.role === 'consultant') {
    return (
      <div className="flex flex-col gap-1">
        <span className={`${INDENT} text-brand ${LABEL}`}>Equipa de consultoria</span>
        <div className="flex items-end gap-3">
          <AssistantMark><UserCheck className="size-4" aria-hidden /></AssistantMark>
          <div className={`${BOT_BUBBLE} max-w-[540px] whitespace-pre-wrap border border-brand bg-signal-soft/30`}>{m.text}</div>
        </div>
      </div>
    )
  }
  if (isHiddenFromOwner(m, conversation)) return null
  const actions = m.proposedActions ?? []
  return (
    <>
      <article aria-label="Resposta do assistente" className="msg-in-bot group/reply flex flex-col gap-1">
        {m.edited && <span className={`${INDENT} text-muted ${LABEL}`}>Revista pela equipa de consultoria</span>}
        <div className={INDENT}>
          {/* The mark follows the bubble alone, whether the thumbs are beside it or under it. */}
          <div className="relative flex w-fit max-w-[540px] flex-col items-start gap-1">
            <div className="relative">
              <span className="absolute bottom-0 right-full mr-3"><AssistantMark /></span>
              <div className={cn(BOT_BUBBLE, 'bg-paper-soft', reveal && 'reveal-in')}>
                <Markdown text={renderCitations(m.text)} />
                {m.answerKind !== 'guidance' && <SourcesList sources={m.sources} organizationSources={m.organizationSources} />}
                {/* Fixed on screen: the notice must not depend on the model's wording. */}
                {m.answerKind === 'guidance' && <p className="mt-2 text-xs text-muted">{GUIDANCE_NOTICE}</p>}
              </div>
            </div>
            {!portfolio && conversation.mine && !m.notAnswered && <Feedback conversation={conversation} message={m} />}
          </div>
        </div>
      </article>
      {actions.length > 0 && (
        <div className={`flex flex-col gap-2 ${AVATAR_INDENT_PAGE}`}>
          {actions.map((a) => {
            const client = portfolio ? clientOf(a) : undefined
            return <ActionCard key={a.id} conversationId={conversation.id} action={a} canAct={conversation.mine && (!portfolio || client !== undefined)} client={client} autoOpen={reveal} />
          })}
        </div>
      )}
    </>
  )
}
