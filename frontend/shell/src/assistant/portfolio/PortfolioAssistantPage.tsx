import { useState, type FormEvent } from 'react'
import { Link, useNavigate, useParams } from 'react-router'
import { Trash2 } from 'lucide-react'
import { Progress } from '../Progress'
import { EmptyState, PageHeader, controlClass } from '@alinha/ui'
import {
  MAX_PORTFOLIO_QUESTION, useAskPortfolio, useDeletePortfolioConversation, usePortfolioConversations,
  type PortfolioConversation, type PortfolioMessage,
} from './api'

/** Where a portfolio conversation lives; `assistant` is reserved at /portfolio so it is never a client's slug. */
const BASE = '/portfolio/assistant'

function Message({ message }: { message: PortfolioMessage }) {
  const mine = message.role === 'user'
  return (
    <li className={mine ? 'self-end max-w-[85%] rounded-[12px] bg-brand px-3 py-2 text-white' : 'self-start max-w-[85%] rounded-[12px] border border-line bg-paper px-3 py-2'}>
      <p className="whitespace-pre-wrap text-[0.9375rem]">{message.text}</p>
      {!mine && message.aiGenerated && <p className="mt-1 text-[0.75rem] text-muted">Gerado por IA. Confirme antes de agir.</p>}
      {!mine && message.sources.length > 0 && (
        <ul aria-label="Fontes" className="mt-1 flex flex-wrap gap-1.5 text-[0.75rem] text-ink-soft">
          {message.sources.map((s) => <li key={s.id} className="rounded-full border border-line px-2">{s.label ?? s.id}</li>)}
        </ul>
      )}
    </li>
  )
}

/**
 * «Assistente» for the consultant across ALL their clients (`/portfolio/assistant`, ADR 0028). Read-only: no action
 * cards and no hand off; to register something the consultant opens the client's own page.
 */
export function PortfolioAssistantPage() {
  const { conversationId } = useParams()
  const navigate = useNavigate()
  const list = usePortfolioConversations()
  const ask = useAskPortfolio()
  const remove = useDeletePortfolioConversation()
  const [text, setText] = useState('')
  const conversations: readonly PortfolioConversation[] = list.data?.conversations ?? []
  const active = conversations.find((c) => c.id === conversationId)

  const submit = (event: FormEvent) => {
    event.preventDefault()
    const question = text.trim()
    if (!question || ask.isPending) return
    ask.mutate({ id: active?.id, text: question }, {
      onSuccess: (conversation) => {
        setText('')
        navigate(`${BASE}/${conversation.id}`, { replace: true })
      },
    })
  }

  return (
    <div className="flex flex-col gap-4">
      <PageHeader title="Assistente" subtitle="Pergunte sobre todos os seus clientes. O assistente só consulta; para registar algo, abra a empresa." />
      <div className="grid gap-4 md:grid-cols-[14rem_1fr]">
        <nav aria-label="Conversas" className="flex flex-col gap-1">
          <Link to={BASE} className="rounded-[8px] border border-line px-2 py-1.5 text-sm font-bold">Nova conversa</Link>
          {conversations.map((c) => (
            <div key={c.id} className="flex items-center gap-1">
              <Link to={`${BASE}/${c.id}`} aria-current={c.id === conversationId ? 'page' : undefined} className="min-w-0 flex-1 truncate rounded-[8px] px-2 py-1.5 text-sm hover:bg-paper">
                {c.topic ?? 'Conversa'}
              </Link>
              <button type="button" aria-label={`Apagar a conversa ${c.topic ?? ''}`.trim()} className="p-1 text-muted hover:text-ink" onClick={() => remove.mutate(c.id, { onSuccess: () => c.id === conversationId && navigate(BASE) })}>
                <Trash2 className="size-4" aria-hidden />
              </button>
            </div>
          ))}
        </nav>
        <section aria-label="Conversa" className="flex flex-col gap-3">
          {active
            ? <ul className="flex flex-col gap-2">{active.messages.map((m) => <Message key={m.id} message={m} />)}</ul>
            : <EmptyState title="Faça uma pergunta">Por exemplo: «Que clientes têm mais conversas à espera?»</EmptyState>}
          {ask.isError && <p role="alert" className="text-sm text-danger">O assistente não está disponível neste momento. A sua pergunta não foi enviada: tente de novo daqui a pouco.</p>}
          {ask.isPending && (ask.stage
            ? <Progress stage={ask.stage} done={ask.done} />
            : <p role="status" className="text-sm text-ink-soft">A consultar os seus clientes…</p>)}
          <form onSubmit={submit} className="flex gap-2">
            <label htmlFor="portfolio-question" className="sr-only">A sua pergunta</label>
            <input
              id="portfolio-question" className={`${controlClass(false, 'md')} flex-1`} value={text} maxLength={MAX_PORTFOLIO_QUESTION}
              onChange={(e) => setText(e.target.value)} placeholder="A sua pergunta sobre os clientes"
            />
            <button type="submit" disabled={ask.isPending || text.trim() === ''} className="rounded-[10px] bg-brand px-4 py-2 font-bold text-white disabled:opacity-50">Perguntar</button>
          </form>
        </section>
      </div>
    </div>
  )
}
