import { useMemo, useState, type ReactNode } from 'react'
import * as Dialog from '@radix-ui/react-dialog'
import { CornerDownLeft, Search } from 'lucide-react'
import { cn } from './cn'

/** Lower case and without accents, so "ambito" finds "Âmbito". */
export const fold = (s: string) => s.normalize('NFD').replace(/\p{M}/gu, '').toLowerCase()

/** True when every word of the query appears somewhere in the text, in any order. */
export function matchesQuery(text: string, query: string): boolean {
  const words = fold(query).split(/\s+/).filter(Boolean)
  const haystack = fold(text)
  return words.every((w) => haystack.includes(w))
}

export interface PaletteEntry {
  id: string
  label: string
  hint?: string
  group: string
  icon?: ReactNode
  /** Content (an asset, a risk): listed only once something is typed, so the empty search stays a short menu. */
  content?: boolean
}

/** A keyboard key, as drawn in the shortcut hints. */
export function Kbd({ children, className }: { children: ReactNode; className?: string }) {
  return (
    <kbd className={cn('inline-grid h-5 min-w-5 place-items-center rounded-[5px] border border-line-soft bg-paper px-1 font-sans text-[0.6875rem] font-bold text-muted', className)}>
      {children}
    </kbd>
  )
}

interface CommandPaletteProps<E extends PaletteEntry> {
  open: boolean
  onOpenChange: (open: boolean) => void
  entries: readonly E[]
  onSelect: (entry: E) => void
  /** The shortcut that opens it, for the hint line (e.g. «Ctrl»). */
  modifier: string
  placeholder?: string
}

/**
 * Search dialog: type, move with the arrow keys, open with Enter. Every word must match somewhere in the label or hint,
 * in any order and ignoring accents. The input is a combobox; the options are `role="option"` and not tab stops.
 */
export function CommandPalette<E extends PaletteEntry>({ open, onOpenChange, entries, onSelect, modifier, placeholder = 'Procurar…' }: CommandPaletteProps<E>) {
  const [query, setQuery] = useState('')
  const [active, setActive] = useState(0)

  const results = useMemo(() => {
    if (!query.trim()) return entries.filter((e) => !e.content)
    return entries.filter((e) => matchesQuery(`${e.label} ${e.hint ?? ''}`, query))
  }, [entries, query])
  const groups = [...new Set(results.map((r) => r.group))]
  const current = results[Math.min(active, results.length - 1)]

  const choose = (entry: E | undefined) => {
    if (!entry) return
    onOpenChange(false)
    setQuery('')
    onSelect(entry)
  }

  return (
    <Dialog.Root open={open} onOpenChange={(o) => { onOpenChange(o); if (!o) setQuery('') }}>
      <Dialog.Portal>
        <Dialog.Overlay className="fixed inset-0 z-[95] bg-ink/30 animate-fade-in" />
        {/* No autoFocus: the dialog moves the focus to the input, the only tabbable element. */}
        <Dialog.Content aria-describedby={undefined} className="fixed left-1/2 top-[14vh] z-[96] w-[min(600px,calc(100vw-32px))] -translate-x-1/2 overflow-hidden rounded-[16px] border border-line-soft bg-paper shadow-[0_24px_60px_rgb(var(--shadow-rgb)/0.22)] animate-pop-in">
          <Dialog.Title className="sr-only">Procurar</Dialog.Title>
          <div className="flex items-center gap-3 border-b border-line-soft px-4">
            <Search className="size-4 text-muted" aria-hidden />
            <input
              value={query}
              placeholder={placeholder}
              aria-label="Procurar"
              role="combobox"
              aria-expanded
              aria-controls="command-list"
              aria-activedescendant={current ? `command-${current.id}` : undefined}
              onChange={(e) => { setQuery(e.target.value); setActive(0) }}
              onKeyDown={(e) => {
                if (e.key === 'ArrowDown') { e.preventDefault(); setActive((a) => Math.min(a + 1, results.length - 1)) }
                if (e.key === 'ArrowUp') { e.preventDefault(); setActive((a) => Math.max(a - 1, 0)) }
                if (e.key === 'Enter') choose(current)
              }}
              className="h-14 flex-1 bg-transparent text-[1rem] outline-none placeholder:text-muted"
            />
            <Kbd>esc</Kbd>
          </div>
          <div id="command-list" role="listbox" aria-label="Resultados" className="max-h-[50vh] overflow-y-auto p-2">
            {results.length === 0 && <p className="px-3 py-8 text-center text-sm text-ink-soft">Nada encontrado para “{query}”.</p>}
            {groups.map((group) => (
              <div key={group} role="group" aria-label={group} className="mb-1">
                <p className="px-3 pb-1 pt-2 text-[0.75rem] font-bold text-muted">{group}</p>
                {results.filter((r) => r.group === group).map((r) => {
                  const selected = r === current
                  return (
                    <div
                      key={r.id}
                      id={`command-${r.id}`}
                      role="option"
                      tabIndex={-1}
                      aria-selected={selected}
                      onMouseMove={() => setActive(results.indexOf(r))}
                      onClick={() => choose(r)}
                      className={cn('flex h-11 cursor-pointer items-center gap-3 rounded-[10px] px-3 text-[0.9375rem]', selected ? 'bg-brand-soft text-brand' : 'text-ink')}
                    >
                      {r.icon && <span className={selected ? 'text-brand' : 'text-muted'}>{r.icon}</span>}
                      <span className="flex-1 truncate font-semibold">{r.label}</span>
                      {r.hint && <span className="truncate text-sm text-ink-soft">{r.hint}</span>}
                      {selected && <CornerDownLeft className="size-4" aria-hidden />}
                    </div>
                  )
                })}
              </div>
            ))}
          </div>
          <div className="flex items-center gap-4 border-t border-line-soft bg-paper-soft px-4 py-2.5 text-[0.75rem] text-muted">
            <span className="flex items-center gap-1.5"><Kbd>↑</Kbd><Kbd>↓</Kbd> navegar</span>
            <span className="flex items-center gap-1.5"><Kbd>↵</Kbd> abrir</span>
            <span className="ml-auto flex items-center gap-1.5"><Kbd>{modifier}</Kbd><Kbd>K</Kbd> abrir em qualquer ecrã</span>
          </div>
        </Dialog.Content>
      </Dialog.Portal>
    </Dialog.Root>
  )
}
