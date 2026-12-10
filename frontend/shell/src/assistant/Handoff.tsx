import { UserCheck } from 'lucide-react'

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
