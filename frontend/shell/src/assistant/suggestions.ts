import { BookOpen, Box, ClipboardCheck, Clock, Grid3x3, PenLine, ShieldCheck, type LucideIcon } from 'lucide-react'

export interface Suggestion {
  label: string
  icon: LucideIcon
  /** Opens the guided policy draft (RF23) instead of asking the assistant. */
  policy?: boolean
}

/** The SME's responsible person and analysts. */
const CLIENT_SUGGESTIONS: readonly Suggestion[] = [
  { label: 'Registar um ativo', icon: Box },
  { label: 'Redigir uma política', icon: PenLine, policy: true },
  { label: 'Em que ponto está a avaliação?', icon: ClipboardCheck },
  { label: 'O que é a NIS2?', icon: BookOpen },
]

/** Consultants, who answer the clients' questions. */
const CONSULTANT_SUGGESTIONS: readonly Suggestion[] = [
  { label: 'Registar um risco', icon: Grid3x3 },
  { label: 'O que tem de constar numa política de segurança?', icon: ShieldCheck },
  { label: 'Que prazos tem a notificação de incidentes na NIS2?', icon: Clock },
  { label: 'O que é a NIS2?', icon: BookOpen },
]

export function suggestionsFor(isConsultant: boolean): readonly Suggestion[] {
  return isConsultant ? CONSULTANT_SUGGESTIONS : CLIENT_SUGGESTIONS
}
