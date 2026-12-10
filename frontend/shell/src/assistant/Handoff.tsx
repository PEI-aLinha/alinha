import { UserCheck } from 'lucide-react'
import { Button } from '@alinha/ui'

export const HANDOFF_LABEL = 'Falar com a equipa de consultoria'

/** The one-click handoff: the conversation so far becomes visible to the organization's consultant. */
export function HandoffButton({ onHandoff, busy, variant = 'ghost' }: { onHandoff: () => void; busy: boolean; variant?: 'ghost' | 'secondary' }) {
  return (
    <Button size="sm" variant={variant} disabled={busy} onClick={onHandoff} icon={<UserCheck className="size-4" aria-hidden />}>
      {HANDOFF_LABEL}
    </Button>
  )
}

/** Under a reply where the assistant itself suggests the consultant. */
export function HandoffSuggestion({ onHandoff, busy }: { onHandoff: () => void; busy: boolean }) {
  return (
    <section aria-label="Sugestão do assistente" className="flex max-w-[85%] flex-col gap-2 self-start rounded-[12px] border border-brand bg-signal-soft/30 px-3.5 py-3">
      <p className="text-[0.8125rem] font-bold leading-normal">Esta pergunta merece a opinião de uma pessoa. A equipa de consultoria pode ajudar.</p>
      <p className="text-[0.75rem] leading-normal text-ink-soft">A conversa até agora fica visível para a equipa.</p>
      <div><HandoffButton onHandoff={onHandoff} busy={busy} variant="secondary" /></div>
    </section>
  )
}

/** Shown to the owner while a consultant is in the conversation. */
export function HandoffBanner() {
  return (
    <div role="status" className="flex items-start gap-2.5 border-b border-brand-soft bg-signal-soft/30 px-4 py-2.5 text-brand">
      <UserCheck className="mt-0.5 size-4 flex-none" aria-hidden />
      <p className="text-[0.7813rem] leading-normal">
        <strong>A equipa de consultoria está nesta conversa. O assistente está em pausa.</strong>{' '}
        A conversa até agora ficou visível para a equipa. Pode continuar a escrever: as suas mensagens chegam à equipa.
      </p>
    </div>
  )
}
