import { useState } from 'react'
import { CircleHelp } from 'lucide-react'
import { Kbd, Modal, cn, matchesQuery } from '@alinha/ui'
import { useSession } from '../session/SessionGate'
import { searchGlossary } from './glossary'
import { guidesFor } from './howTo'
import { MOD_KEY } from './useCommandMenu'

/** The help button: words, how to do the main tasks, keyboard shortcuts and who to ask. */
export function HelpMenu({ compact }: { compact?: boolean }) {
  const [open, setOpen] = useState(false)
  return (
    <>
      <button
        type="button"
        aria-label="Ajuda"
        onClick={() => setOpen(true)}
        className={cn('grid place-items-center rounded-full text-ink-soft transition-colors hover:bg-paper-deep/60 hover:text-ink', compact ? 'size-11' : 'size-10')}
      >
        <CircleHelp className="size-5" aria-hidden />
      </button>
      {open && <HelpDialog onClose={() => setOpen(false)} />}
    </>
  )
}

function HelpDialog({ onClose }: { onClose: () => void }) {
  const { me } = useSession()
  const [query, setQuery] = useState('')
  const terms = searchGlossary(query, matchesQuery)
  const guides = guidesFor(me.roles)
  return (
    <Modal open onOpenChange={(o) => !o && onClose()} title="Ajuda" description="Palavras técnicas, como fazer as tarefas principais e atalhos." width={600}>
      <div className="flex flex-col gap-6">
        <section aria-labelledby="help-glossary" className="flex flex-col gap-3">
          <h3 id="help-glossary" className="text-[0.9375rem] font-extrabold">Glossário</h3>
          <input
            type="search"
            aria-label="Procurar no glossário"
            placeholder="Ex.: ativo, MFA, NIS2"
            value={query}
            onChange={(e) => setQuery(e.target.value)}
            className="h-11 rounded-[10px] border border-line bg-paper px-3 text-[0.9375rem] outline-none focus-visible:outline-2 focus-visible:outline-brand"
          />
          <dl className="flex max-h-[34vh] flex-col gap-3 overflow-y-auto pr-1" aria-live="polite">
            {terms.length === 0 && <p className="text-sm text-ink-soft">Nenhuma palavra encontrada para “{query}”.</p>}
            {terms.map((e) => (
              <div key={e.term} className="flex flex-col gap-0.5">
                <dt className="text-[0.9375rem] font-bold">{e.term}</dt>
                <dd className="text-sm leading-relaxed text-ink-soft">
                  {e.short}
                  {e.example && <span className="block text-muted">Exemplo: {e.example}</span>}
                </dd>
              </div>
            ))}
          </dl>
        </section>
        {guides.length > 0 && (
          <section aria-labelledby="help-how" className="flex flex-col gap-1">
            <h3 id="help-how" className="text-[0.9375rem] font-extrabold">Como fazer</h3>
            {guides.map(([question, answer]) => (
              <details key={question} className="border-b border-line-soft py-2 last:border-0">
                <summary className="cursor-pointer text-sm font-bold text-ink hover:text-brand">{question}</summary>
                <p className="mt-1.5 text-sm leading-relaxed text-ink-soft">{answer}</p>
              </details>
            ))}
          </section>
        )}
        <section aria-labelledby="help-keys" className="flex flex-col gap-2">
          <h3 id="help-keys" className="text-[0.9375rem] font-extrabold">Atalhos</h3>
          <ul className="flex flex-col gap-1.5 text-sm text-ink-soft">
            <li className="flex items-center gap-2"><Kbd>{MOD_KEY}</Kbd><Kbd>K</Kbd> Procurar páginas e conteúdos</li>
            <li className="flex items-center gap-2"><Kbd>↑</Kbd><Kbd>↓</Kbd><Kbd>↵</Kbd> Escolher e abrir um resultado da pesquisa</li>
            <li className="flex items-center gap-2"><Kbd>esc</Kbd> Fechar uma janela ou um painel</li>
          </ul>
        </section>
      </div>
    </Modal>
  )
}
