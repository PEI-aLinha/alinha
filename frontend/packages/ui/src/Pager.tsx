import { useEffect, useMemo, useState } from 'react'
import { ChevronLeft, ChevronRight } from 'lucide-react'
import { cn } from './cn'

/** Page state over a list kept in memory. If the list shrinks below the current page, it goes to the last page that exists. */
export function usePaged<T>(items: readonly T[], pageSize: number) {
  const [requested, setPage] = useState(0)
  const pageCount = Math.max(1, Math.ceil(items.length / pageSize))
  const page = Math.min(Math.max(0, requested), pageCount - 1)
  useEffect(() => { if (requested !== page) setPage(page) }, [requested, page])
  const shown = useMemo(() => items.slice(page * pageSize, (page + 1) * pageSize), [items, page, pageSize])
  return { shown, page, pageCount, setPage, total: items.length, pageSize }
}

const arrowCls = 'rounded-md p-1.5 hover:bg-paper-soft hover:text-ink disabled:opacity-40 disabled:hover:bg-transparent'

/** "1–20 de 45" and two arrows. Renders nothing when everything fits on one page. */
export function Pager({ page, pageSize, total, onPage, className }: { page: number; pageSize: number; total: number; onPage: (page: number) => void; className?: string }) {
  const pageCount = Math.max(1, Math.ceil(total / pageSize))
  if (pageCount <= 1) return null
  return (
    <nav aria-label="Páginas" className={cn('flex items-center justify-between gap-3 border-t border-line-soft px-5 py-2.5 text-[0.8125rem] text-muted', className)}>
      <span aria-live="polite">{page * pageSize + 1}–{Math.min(total, (page + 1) * pageSize)} de {total}</span>
      <span className="flex items-center gap-1">
        <button type="button" aria-label="Página anterior" disabled={page === 0} onClick={() => onPage(page - 1)} className={arrowCls}>
          <ChevronLeft className="size-4" aria-hidden />
        </button>
        <button type="button" aria-label="Página seguinte" disabled={page >= pageCount - 1} onClick={() => onPage(page + 1)} className={arrowCls}>
          <ChevronRight className="size-4" aria-hidden />
        </button>
      </span>
    </nav>
  )
}
