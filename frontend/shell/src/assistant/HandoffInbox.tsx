import { Link } from 'react-router'
import { UserCheck } from 'lucide-react'
import { useHost } from '@alinha/plugin-sdk'
import { ASSISTANT_PATH } from '../routing/plugins'
import { useHandoffInbox, type HandoffInboxItem } from './api'

const REASON: Readonly<Record<HandoffInboxItem['reason'], string>> = {
  requested: 'Pediu para falar com a equipa',
  low_confidence: 'O assistente não tinha a certeza',
  out_of_scope: 'Fora do que o assistente sabe',
}

const since = (iso: string) => {
  const date = new Date(iso)
  return Number.isNaN(date.getTime()) ? '' : date.toLocaleString('pt-PT', { day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit' })
}

/**
 * The consultant's inbox of the assistant: the conversations that wait for a person, in every client organization.
 * Each opens the conversation on that client's «Assistente» page. Nothing for anyone who cannot review,
 * and silent while it is empty or unavailable (the sidebar is not the place for an error).
 */
export function HandoffInbox() {
  const { can, organizations } = useHost()
  const allowed = can('conversation', 'review')
  const inbox = useHandoffInbox(allowed)
  const items = Array.isArray(inbox.data) ? inbox.data : []
  if (!allowed || items.length === 0) return null
  return (
    <section aria-label="Conversas à espera da equipa" className="flex flex-col gap-1.5 rounded-[12px] border border-brand bg-signal-soft/30 px-3 py-2.5">
      <h2 className="flex items-center gap-1.5 text-[0.8125rem] font-extrabold text-brand">
        <UserCheck className="size-4" aria-hidden />
        À espera da equipa
        <span aria-label={`${items.length} conversas`} className="ml-auto rounded-full bg-brand px-2 text-[0.6875rem] text-white">{items.length}</span>
      </h2>
      <ul className="flex flex-col gap-1">
        {items.map((item) => {
          const slug = organizations?.find((o) => o.id === item.organizationId)?.slug
          const body = (
            <>
              <span className="block truncate text-[0.8125rem] font-bold">{item.organizationName}</span>
              <span className="block text-[0.75rem] text-ink-soft">{REASON[item.reason]} · {since(item.handedOffAt)}</span>
            </>
          )
          return (
            <li key={item.conversationId}>
              {slug
                ? <Link to={`/portfolio/${encodeURIComponent(slug)}/${ASSISTANT_PATH}/${item.conversationId}`} className="block rounded-[8px] px-1.5 py-1 hover:bg-paper focus-visible:outline-2 focus-visible:outline-brand">{body}</Link>
                : <div className="px-1.5 py-1">{body}</div>}
            </li>
          )
        })}
      </ul>
    </section>
  )
}
