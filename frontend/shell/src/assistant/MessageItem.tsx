import { Clock, Info, UserCheck } from 'lucide-react'
import type { Conversation, Message } from './api'
import { ActionCard } from './ActionCard'
import { AssistantMark } from './AssistantMark'
import { Feedback } from './Feedback'
import { Markdown } from '@alinha/ui'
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
const INDENT = 'pl-[42px]'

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
    <div className="flex flex-col gap-1">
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
}

/** A held reply stays hidden from its owner until a consultant approves it (AI drafts, humans decide). */
export const isHiddenFromOwner = (m: Message, c: Conversation) =>
  c.mine && m.role === 'assistant' && m.heldForReview && c.status === 'awaiting_review'

export function MessageItem({ message: m, conversation }: MessageItemProps) {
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
      <article aria-label="Resposta do assistente" className="group/reply flex flex-col gap-1">
        {m.edited && <span className={`${INDENT} text-muted ${LABEL}`}>Revista pela equipa de consultoria</span>}
        <div className={INDENT}>
          {/* The mark follows the bubble alone, whether the thumbs are beside it or under it. */}
          <div className="relative flex w-fit max-w-[540px] flex-col items-start gap-1">
            <div className="relative">
              <span className="absolute bottom-0 right-full mr-3"><AssistantMark /></span>
              <div className={`${BOT_BUBBLE} bg-paper-soft`}>
                <Markdown text={renderCitations(m.text)} />
                {m.answerKind !== 'guidance' && <SourcesList sources={m.sources} organizationSources={m.organizationSources} />}
                {/* Fixed on screen: the notice must not depend on the model's wording. */}
                {m.answerKind === 'guidance' && <p className="mt-2 text-xs text-muted">{GUIDANCE_NOTICE}</p>}
              </div>
            </div>
            {conversation.mine && !m.notAnswered && <Feedback conversation={conversation} message={m} />}
          </div>
        </div>
      </article>
      {actions.length > 0 && (
        <div className="flex flex-col gap-2 group-data-[layout=page]/thread:md:pl-[42px]">
          {actions.map((a) => <ActionCard key={a.id} conversationId={conversation.id} action={a} canAct={conversation.mine} />)}
        </div>
      )}
    </>
  )
}
