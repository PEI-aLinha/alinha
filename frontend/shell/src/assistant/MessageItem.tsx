import { useState } from 'react'
import { Clock, Info, UserCheck } from 'lucide-react'
import { AIBadge, AskConsultant } from '@alinha/ui'
import type { Conversation, Message, OrganizationSource } from './api'
import { ActionCard } from './ActionCard'
import { Feedback } from './Feedback'
import { HandoffButton, HandoffSuggestion } from './Handoff'
import { Markdown } from './Markdown'
import { SourcesList } from './SourcesList'

const ORG_CITATION = /\[(org:[a-z0-9_-]+)\]/gi
const ORG_FALLBACK = 'Dados da organização'

/** Shows `[org:<section>]` citations as «[Dados da organização: <label>]»; legislation citations stay as they are. */
export function renderCitations(text: string, organizationSources: readonly OrganizationSource[]): string {
  return text.replace(ORG_CITATION, (_, id: string) => {
    const label = organizationSources.find((s) => s.id === id)?.label
    return label ? `[${ORG_FALLBACK}: ${label}]` : `[${ORG_FALLBACK}]`
  })
}

const LABEL = 'text-[0.75rem] font-bold'
const BOT_BUBBLE = 'max-w-[85%] self-start break-words rounded-[16px_16px_16px_4px] border px-3.5 py-2.5 text-[0.9375rem] leading-normal'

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
      <div className="max-w-[85%] self-end whitespace-pre-wrap break-words rounded-[16px_16px_4px_16px] bg-brand px-3.5 py-2.5 text-[0.9375rem] leading-normal text-white">
        {text}
      </div>
    </div>
  )
}

interface MessageItemProps {
  message: Message
  conversation: Conversation
  /** The user's question this reply answers (for the email to the consultant). */
  question: string
  consultantEmail: string | null
  /** The owner may pass the conversation to the consultant now (not a consultant, not already handed off). */
  canHandoff: boolean
  onHandoff: () => void
  handoffBusy: boolean
}

/** A held reply stays hidden from its owner until a consultant approves it (AI drafts, humans decide). */
export const isHiddenFromOwner = (m: Message, c: Conversation) =>
  c.mine && m.role === 'assistant' && m.heldForReview && c.status === 'awaiting_review'

export function MessageItem({ message: m, conversation, question, consultantEmail, canHandoff, onHandoff, handoffBusy }: MessageItemProps) {
  const [asking, setAsking] = useState(false)
  if (m.role === 'notice') return <Notice text={m.text} inReview={conversation.status === 'awaiting_review'} />
  if (m.role === 'user') return <UserBubble text={m.text} fromClient={!conversation.mine} />
  if (m.role === 'consultant') {
    return (
      <div className="flex flex-col gap-1">
        <span className={`flex items-center gap-1 self-start text-brand ${LABEL}`}><UserCheck className="size-3" aria-hidden />Equipa de consultoria</span>
        <div className={`${BOT_BUBBLE} whitespace-pre-wrap border-brand bg-signal-soft/30`}>{m.text}</div>
      </div>
    )
  }
  if (isHiddenFromOwner(m, conversation)) return null
  const showAsk = m.notAnswered || asking
  const actions = m.proposedActions ?? []
  return (
    <>
      <article aria-label="Resposta do assistente" className="flex flex-col gap-2">
        <span className="flex flex-wrap items-center gap-2 self-start">
          {m.aiGenerated && <AIBadge kind="info" />}
          {m.answerKind === 'guidance' && <span className={`text-muted ${LABEL}`}>Orientação geral — não é aconselhamento legal</span>}
          {m.edited && <span className={`text-muted ${LABEL}`}>Revista pela equipa de consultoria</span>}
        </span>
        <div className={`${BOT_BUBBLE} border-brand-soft bg-paper`}><Markdown text={renderCitations(m.text, m.organizationSources)} /></div>
        {m.answerKind !== 'guidance' && <SourcesList sources={m.sources} organizationSources={m.organizationSources} />}
        {conversation.mine && !m.notAnswered && <Feedback conversation={conversation} message={m} />}
        {showAsk
          ? (
            <div className="flex flex-wrap items-center gap-2">
              <AskConsultant email={consultantEmail} question={question} />
              {canHandoff && <HandoffButton onHandoff={onHandoff} busy={handoffBusy} />}
            </div>
          )
          : conversation.mine && (
            <button type="button" onClick={() => setAsking(true)} className="self-start text-[0.75rem] font-bold text-brand underline-offset-2 hover:underline">
              Precisa de mais ajuda?
            </button>
          )}
      </article>
      {m.handoffSuggested && canHandoff && <HandoffSuggestion onHandoff={onHandoff} busy={handoffBusy} />}
      {actions.map((a) => <ActionCard key={a.id} conversationId={conversation.id} action={a} canAct={conversation.mine} />)}
    </>
  )
}
