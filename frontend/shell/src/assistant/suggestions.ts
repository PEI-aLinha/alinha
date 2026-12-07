import type { ConversationKind } from './api'

export interface Suggestion {
  label: string
  /** The kind of conversation it starts, when it starts one. */
  kind: ConversationKind
}

export const GREETING =
  'Olá! Sou o assistente da aLinha. Posso ajudar a perceber os riscos, o roadmap e os requisitos da NIS2, do RGPD e do AI Act.'

// The guided policy draft (RF23/US18: the assistant asks about the organization, then drafts) is post-MVP, so it is
// not suggested yet. A draft asked for in free text is still held for the consultant (RF24, RNF12).

/** The SME's responsible person and analysts. */
const CLIENT_SUGGESTIONS: readonly Suggestion[] = [
  { label: 'O que é a NIS2?', kind: 'question' },
  { label: 'Explicar os riscos altos', kind: 'question' },
  { label: 'Quais são as minhas responsabilidades?', kind: 'question' },
  { label: 'Que prazos tem a notificação de incidentes na NIS2?', kind: 'question' },
]

/** Consultants, who answer the clients' questions. */
const CONSULTANT_SUGGESTIONS: readonly Suggestion[] = [
  { label: 'O que é a NIS2?', kind: 'question' },
  { label: 'Explicar os riscos altos', kind: 'question' },
  { label: 'O que tem de constar numa política de segurança?', kind: 'question' },
  { label: 'Que prazos tem a notificação de incidentes na NIS2?', kind: 'question' },
]

export function suggestionsFor(isConsultant: boolean): readonly Suggestion[] {
  return isConsultant ? CONSULTANT_SUGGESTIONS : CLIENT_SUGGESTIONS
}
