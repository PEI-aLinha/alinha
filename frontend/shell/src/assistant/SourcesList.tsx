import { useId, useState } from 'react'
import { BookOpen } from 'lucide-react'
import { ApiError, errorMessage } from '@alinha/plugin-sdk'
import type { OrganizationSource } from './api'
import { useSourceExcerpt } from './api'

/** The excerpt of one legislation source, as plain text (it is untrusted data: never rendered as HTML). */
function Excerpt({ reference, id }: { reference: string; id: string }) {
  const excerpt = useSourceExcerpt(reference)
  let content
  if (excerpt.isPending) content = <p role="status" className="text-muted">A carregar o texto…</p>
  else if (excerpt.isError) {
    const missing = excerpt.error instanceof ApiError && excerpt.error.status === 404
    content = (
      <p role="alert" className="font-semibold text-danger">
        {missing ? 'Não encontrámos o texto desta fonte.' : `Não foi possível mostrar o texto. ${errorMessage(excerpt.error)}`}
      </p>
    )
  } else content = <p className="whitespace-pre-wrap break-words">{excerpt.data.text}</p>
  return (
    <div id={id} role="region" aria-label={`Texto da fonte ${reference}`} className="mt-1 max-h-48 overflow-y-auto rounded-[10px] border border-line-soft bg-paper-soft px-3 py-2 text-[0.8125rem] leading-normal text-ink">
      {content}
    </div>
  )
}

/**
 * The sources of a reply (RNF14), folded into one «N fontes» chip. Open, each legislation reference shows its text
 * below, from the knowledge base; the organization's own data is shown apart so nobody takes a fact about the company
 * for the law.
 */
export function SourcesList({ sources, organizationSources }: { sources: readonly string[]; organizationSources: readonly OrganizationSource[] }) {
  const [open, setOpen] = useState<string | null>(null)
  const [listed, setListed] = useState(false)
  const listId = useId()
  const count = sources.length + organizationSources.length
  if (count === 0) return null
  return (
    <div className="mt-2 flex flex-col items-start gap-1.5">
      <button type="button" aria-expanded={listed} aria-controls={listed ? listId : undefined} onClick={() => setListed((v) => !v)}
        className="inline-flex min-h-[26px] items-center gap-1.5 rounded-full border border-brand-soft bg-paper px-2.5 text-[0.75rem] font-bold text-brand hover:bg-paper-soft focus-visible:outline-2 focus-visible:outline-signal">
        <BookOpen className="size-[13px]" aria-hidden />{count === 1 ? '1 fonte' : `${count} fontes`}
      </button>
      {listed && (
      <ul id={listId} aria-label="Fontes da resposta" className="flex flex-col gap-1 text-[0.8125rem] text-ink-soft">
        {sources.map((source, i) => {
          const id = `source-${i}-${source.replace(/[^A-Za-z0-9]/g, '')}`
          const expanded = open === source
          return (
            <li key={source}>
              <button type="button" aria-expanded={expanded} aria-controls={expanded ? id : undefined}
                onClick={() => setOpen(expanded ? null : source)}
                className="inline-flex min-h-8 items-center gap-1.5 rounded-[8px] border border-brand-soft bg-paper px-2 py-1 text-left font-semibold text-brand hover:bg-paper-soft focus-visible:outline-2 focus-visible:outline-signal">
                <BookOpen className="size-3.5 flex-none" aria-hidden />{source}
              </button>
              {expanded && <Excerpt reference={source} id={id} />}
            </li>
          )
        })}
        {organizationSources.map((source) => (
          <li key={source.id} data-kind="organization">
            <span className="font-semibold">Dados da organização:</span> {source.label}
          </li>
        ))}
      </ul>
      )}
    </div>
  )
}
