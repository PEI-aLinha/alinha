import type { ConversationKind } from './api'

export interface Suggestion {
  label: string
  /** The kind of conversation it starts, when it starts one. */
  kind: ConversationKind
}

export const GREETING =
  'Olá! Sou o assistente da aLinha. Posso ajudar a perceber os riscos, o roadmap e os requisitos da NIS2, do RGPD e do AI Act.'

const POLICY_DRAFT: Suggestion = { label: 'Preparar um rascunho de política de segurança', kind: 'policy_draft' }

/** The SME's responsible person and analysts. */
const CLIENT_SUGGESTIONS: readonly Suggestion[] = [
  { label: 'O que é a NIS2?', kind: 'question' },
  { label: 'Explicar os riscos altos', kind: 'question' },
  POLICY_DRAFT,
  { label: 'Quais são as minhas responsabilidades?', kind: 'question' },
]

/** Consultants, who answer the clients' questions. */
const CONSULTANT_SUGGESTIONS: readonly Suggestion[] = [
  { label: 'O que é a NIS2?', kind: 'question' },
  { label: 'Explicar os riscos altos', kind: 'question' },
  POLICY_DRAFT,
  { label: 'Que prazos tem a notificação de incidentes na NIS2?', kind: 'question' },
]

export function suggestionsFor(isConsultant: boolean): readonly Suggestion[] {
  return isConsultant ? CONSULTANT_SUGGESTIONS : CLIENT_SUGGESTIONS
}
