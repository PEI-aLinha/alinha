import { useRef, useState, type ReactNode } from 'react'
import * as Popover from '@radix-ui/react-popover'
import { Clock, Pencil, UserCheck, X } from 'lucide-react'
import { Button, cn } from '@alinha/ui'
import type { Conversation } from './api'
import { groupByDate } from './history'

export const NEW_LABEL = 'Nova conversa'
const MAX_TOPIC = 40

export interface ConversationNavProps {
  conversations: readonly Conversation[]
  /** null: the new, not yet saved conversation. */
  activeId: string | null
  onSelect: (id: string) => void
  onAdd: () => void
  /** Absent: the conversations cannot be renamed (the portfolio assistant). */
  onRename?: (id: string, topic: string) => void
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

function useRename(onRename: ConversationNavProps['onRename']) {
  const [editingId, setEditingId] = useState<string | null>(null)
  const done = (c: Conversation) => (name: string | null) => {
    setEditingId(null)
    const topic = name?.replace(/\s+/g, ' ').trim()
    if (topic && topic !== c.topic) onRename?.(c.id, topic)
  }
  return { editingId, start: setEditingId, done }
}

const iconBtn = 'flex size-8 flex-none items-center justify-center rounded-[8px] text-ink-soft hover:bg-paper-deep/60 hover:text-ink focus-visible:outline-2 focus-visible:outline-signal'

function ItemActions({ conversation: c, onRename, onDelete }: { conversation: Conversation; onRename?: () => void; onDelete: () => void }) {
  // Deleting cannot be undone: a second, explicit click confirms it.
  const [confirming, setConfirming] = useState(false)
  if (!c.mine) return null
  const label = labelOf(c)
  if (confirming) {
    return (
      <span role="group" aria-label={`Apagar a conversa ${label}?`} className="flex flex-none items-center gap-1 pr-1">
        <Button size="sm" variant="danger" onClick={() => { setConfirming(false); onDelete() }}>Confirmar apagar</Button>
        <Button size="sm" variant="ghost" onClick={() => setConfirming(false)}>Cancelar</Button>
      </span>
    )
  }
  // Shown on hover and on keyboard focus; always where there is no pointer to hover with.
  return (
    <span className="hidden flex-none group-focus-within:flex group-hover:flex [@media(hover:none)]:flex">
      {onRename && (
        <button type="button" onClick={onRename} aria-label={`Mudar o nome da conversa ${label}`} title="Mudar o nome" className={iconBtn}>
          <Pencil className="size-3.5" aria-hidden />
        </button>
      )}
      <button type="button" onClick={() => setConfirming(true)} aria-label={`Apagar a conversa ${label}`} title="Apagar" className={iconBtn}>
        <X className="size-3.5" aria-hidden />
      </button>
    </span>
  )
}

/**
 * «Histórico»: the conversations grouped by date, in a popover, with rename and delete. `children` is the trigger
 * button. Choosing another conversation closes it and leaves the focus to the thread's composer.
 */
export function HistoryMenu({ conversations, activeId, onSelect, onRename, onDelete, children }: Omit<ConversationNavProps, 'onAdd'> & { children: ReactNode }) {
  const [open, setOpen] = useState(false)
  const rename = useRename(onRename)
  const picked = useRef(false)

  const choose = (id: string) => {
    picked.current = id !== activeId
    setOpen(false)
    onSelect(id)
  }

  return (
    <Popover.Root open={open} onOpenChange={setOpen}>
      <Popover.Trigger asChild>{children}</Popover.Trigger>
      <Popover.Portal>
        <Popover.Content
          align="end"
          sideOffset={8}
          alignOffset={-20}
          collisionPadding={12}
          aria-label="Histórico de conversas"
          // While renaming, Esc cancels the name, not the whole list.
          onEscapeKeyDown={(e) => { if (rename.editingId) e.preventDefault() }}
          onCloseAutoFocus={(e) => { if (picked.current) e.preventDefault(); picked.current = false }}
          className="z-[96] flex max-h-[min(420px,var(--radix-popover-content-available-height))] w-[330px] max-w-[calc(100vw-24px)] flex-col overflow-y-auto rounded-[14px] border border-line-soft bg-paper p-2 shadow-[0_18px_48px_rgb(var(--shadow-rgb)/0.16)] animate-pop-in"
        >
          {conversations.length === 0 && <p className="px-2.5 py-3 text-[0.8125rem] text-muted">Ainda não há conversas.</p>}
          {groupByDate(conversations).map((group) => (
            <section key={group.label} aria-label={group.label}>
              <h3 aria-hidden className="eyebrow px-2.5 pb-1 pt-2.5 text-[0.6875rem] uppercase tracking-[0.08em] text-muted">{group.label}</h3>
              <ul className="flex flex-col">
                {group.conversations.map((c) => {
                  const selected = c.id === activeId
                  return (
                    <li key={c.id} className={cn('group flex items-center rounded-[9px]', selected ? 'bg-brand-soft/40 text-brand' : 'hover:bg-paper-soft')}>
                      {rename.editingId === c.id ? (
                        <RenameField initial={c.topic ?? ''} onDone={rename.done(c)} className="h-10 w-full" />
                      ) : (
                        <>
                          <button type="button" aria-current={selected || undefined} title={labelOf(c)} onClick={() => choose(c.id)}
                            className="flex min-h-10 min-w-0 flex-1 items-center gap-2 rounded-[9px] px-2.5 text-left text-[0.8125rem] font-semibold focus-visible:outline-2 focus-visible:outline-signal">
                            <span className="truncate">{labelOf(c)}</span>
                            <StatusMarks conversation={c} />
                          </button>
                          <ItemActions conversation={c} onRename={onRename && (() => rename.start(c.id))} onDelete={() => onDelete(c.id)} />
                        </>
                      )}
                    </li>
                  )
                })}
              </ul>
            </section>
          ))}
        </Popover.Content>
      </Popover.Portal>
    </Popover.Root>
  )
}
