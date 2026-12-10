import { useRef, useState } from 'react'
import { Clock, Pencil, Plus, UserCheck, X } from 'lucide-react'
import { Button, cn } from '@alinha/ui'
import type { Conversation } from './api'

export const NEW_LABEL = 'Nova conversa'
const MAX_TOPIC = 40

export interface ConversationNavProps {
  conversations: readonly Conversation[]
  /** null: the new, not yet saved conversation. */
  activeId: string | null
  onSelect: (id: string) => void
  onAdd: () => void
  onRename: (id: string, topic: string) => void
  onDelete: (id: string) => void
}

export const labelOf = (c: Conversation) => c.topic ?? NEW_LABEL

function StatusMarks({ conversation }: { conversation: Conversation }) {
  if (conversation.status === 'awaiting_review') {
    return (
      <>
        <Clock className="size-3.5 flex-none" aria-hidden />
        <span className="sr-only">à espera de revisão</span>
      </>
    )
  }
  if (conversation.status === 'handed_off') {
    return (
      <span className="flex flex-none items-center gap-1 rounded-full bg-signal-soft px-1.5 text-[0.6875rem] font-bold text-brand">
        <UserCheck className="size-3" aria-hidden />{conversation.mine ? 'Com a equipa' : 'Pede ajuda'}
      </span>
    )
  }
  if (conversation.status === 'reviewed') {
    return <span className="flex-none rounded-full bg-signal-soft px-1.5 text-[0.6875rem] font-bold text-brand">Revista</span>
  }
  return null
}

/** Enter or leaving the field saves; Esc cancels (and does not close the assistant). */
function RenameField({ initial, onDone, className }: { initial: string; onDone: (name: string | null) => void; className?: string }) {
  const done = useRef(false)
  const finish = (name: string | null) => {
    if (done.current) return
    done.current = true
    onDone(name)
  }
  return (
    <input
      autoFocus
      defaultValue={initial}
      maxLength={MAX_TOPIC}
      aria-label="Nome da conversa"
      onFocus={(e) => e.currentTarget.select()}
      onBlur={(e) => finish(e.currentTarget.value)}
      onKeyDown={(e) => {
        if (e.key === 'Enter') { e.preventDefault(); finish(e.currentTarget.value) }
        if (e.key === 'Escape') { e.stopPropagation(); e.nativeEvent.stopImmediatePropagation(); finish(null) }
      }}
      className={cn('min-w-0 rounded-[8px] border border-brand bg-paper px-2.5 text-[0.8125rem] font-bold text-brand outline-none', className)}
    />
  )
}

function useRename(onRename: (id: string, topic: string) => void) {
  const [editingId, setEditingId] = useState<string | null>(null)
  const done = (c: Conversation) => (name: string | null) => {
    setEditingId(null)
    const topic = name?.replace(/\s+/g, ' ').trim()
    if (topic && topic !== c.topic) onRename(c.id, topic)
  }
  return { editingId, start: setEditingId, done }
}

const iconBtn = 'flex size-9 flex-none items-center justify-center rounded-full hover:bg-black/10 focus-visible:outline-2 focus-visible:outline-signal'

function ItemActions({ conversation: c, onRename, onDelete }: { conversation: Conversation; onRename: () => void; onDelete: () => void }) {
  // Deleting cannot be undone: a second, explicit click confirms it.
  const [confirming, setConfirming] = useState(false)
  if (!c.mine) return null
  const label = labelOf(c)
  if (confirming) {
    return (
      <span role="group" aria-label={`Apagar a conversa ${label}?`} className="mr-1 flex flex-none items-center gap-1">
        <Button size="sm" variant="danger" onClick={() => { setConfirming(false); onDelete() }}>Confirmar apagar</Button>
        <Button size="sm" variant="ghost" onClick={() => setConfirming(false)}>Cancelar</Button>
      </span>
    )
  }
  return (
    <>
      <button type="button" onClick={onRename} aria-label={`Mudar o nome da conversa ${label}`} title="Mudar o nome" className={iconBtn}>
        <Pencil className="size-3.5" aria-hidden />
      </button>
      <button type="button" onClick={() => setConfirming(true)} aria-label={`Apagar a conversa ${label}`} title="Apagar" className={cn(iconBtn, 'mr-1')}>
        <X className="size-3.5" aria-hidden />
      </button>
    </>
  )
}

/** Horizontal tabs: the compact panel (and small screens in the expanded one). */
export function ConversationTabs({ conversations, activeId, onSelect, onAdd, onRename, onDelete }: ConversationNavProps) {
  const rename = useRename(onRename)
  return (
    <div role="tablist" aria-label="Conversas" className="flex items-center gap-1.5 overflow-x-auto border-b border-brand-soft bg-paper px-3 py-2">
      {activeId === null && (
        <button type="button" role="tab" aria-selected className="flex min-h-10 flex-none items-center rounded-full border border-brand bg-brand px-3.5 text-[0.8125rem] font-bold text-white">
          {NEW_LABEL}
        </button>
      )}
      {conversations.map((c) => {
        const selected = c.id === activeId
        if (rename.editingId === c.id) {
          return <RenameField key={c.id} initial={c.topic ?? ''} onDone={rename.done(c)} className="h-10 w-[180px] flex-none rounded-full px-3.5" />
        }
        return (
          <div key={c.id} className={cn('flex flex-none items-center rounded-full border', selected ? 'border-brand bg-brand text-white' : 'border-brand-soft bg-paper text-brand')}>
            <button type="button" role="tab" aria-selected={selected} title={labelOf(c)} onClick={() => onSelect(c.id)}
              className="flex min-h-10 min-w-0 max-w-[170px] items-center gap-1.5 rounded-full px-3.5 text-[0.8125rem] font-bold focus-visible:outline-2 focus-visible:outline-signal">
              <span className="truncate">{labelOf(c)}</span>
              <StatusMarks conversation={c} />
            </button>
            {selected && <ItemActions conversation={c} onRename={() => rename.start(c.id)} onDelete={() => onDelete(c.id)} />}
          </div>
        )
      })}
      <button type="button" onClick={onAdd} aria-label={NEW_LABEL} title={NEW_LABEL}
        className="flex size-10 flex-none items-center justify-center rounded-full border border-dashed border-brand-soft bg-paper text-brand hover:bg-paper-soft focus-visible:outline-2 focus-visible:outline-signal">
        <Plus className="size-4" aria-hidden />
      </button>
    </div>
  )
}

/** The list on the left of the expanded mode. */
export function ConversationSidebar({ conversations, activeId, onSelect, onAdd, onRename, onDelete }: ConversationNavProps) {
  const rename = useRename(onRename)
  return (
    <aside aria-label="Lista de conversas" className="hidden w-[260px] flex-none flex-col gap-3 border-r border-brand-soft bg-paper p-3 md:flex">
      <button type="button" onClick={onAdd}
        className="flex min-h-11 items-center gap-2 rounded-[12px] border border-brand-soft bg-paper px-3.5 text-[0.9375rem] font-bold text-brand hover:bg-paper-soft focus-visible:outline-2 focus-visible:outline-signal">
        <Plus className="size-4" aria-hidden />{NEW_LABEL}
      </button>
      <div role="tablist" aria-orientation="vertical" aria-label="Conversas" className="flex min-h-0 flex-1 flex-col gap-1 overflow-y-auto">
        {conversations.map((c) => {
          const selected = c.id === activeId
          if (rename.editingId === c.id) {
            return <RenameField key={c.id} initial={c.topic ?? ''} onDone={rename.done(c)} className="min-h-11 w-full flex-none rounded-[10px] px-3" />
          }
          return (
            <div key={c.id} className={cn('group flex flex-none items-center rounded-[10px] border', selected ? 'border-brand-soft text-brand' : 'border-transparent text-ink-soft hover:bg-paper-soft')}>
              <button type="button" role="tab" aria-selected={selected} title={labelOf(c)} onClick={() => onSelect(c.id)}
                className={cn('flex min-h-11 min-w-0 flex-1 items-center gap-2 rounded-[10px] pl-3 pr-1 text-left text-[0.8125rem] focus-visible:outline-2 focus-visible:outline-signal', selected ? 'font-bold' : 'font-semibold')}>
                <span className="truncate">{labelOf(c)}</span>
                <StatusMarks conversation={c} />
              </button>
              <ItemActions conversation={c} onRename={() => rename.start(c.id)} onDelete={() => onDelete(c.id)} />
            </div>
          )
        })}
      </div>
    </aside>
  )
}
