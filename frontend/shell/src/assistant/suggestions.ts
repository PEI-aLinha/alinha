export interface Suggestion {
  label: string
}

export const GREETING =
  'Olá! Sou o assistente da aLinha. Posso ajudar a perceber os riscos, o roadmap e os requisitos da NIS2, do RGPD e do AI Act.'

// The guided policy draft (RF23/US18: the assistant asks about the organization, then drafts) is post-MVP, so it is
// not suggested yet. A draft asked for in free text is still held for the consultant (RF24, RNF12).

/** The SME's responsible person and analysts. */
const CLIENT_SUGGESTIONS: readonly Suggestion[] = [
  { label: 'O que é a NIS2?' },
  { label: 'Explicar os riscos altos' },
  { label: 'Quais são as minhas responsabilidades?' },
  { label: 'Que prazos tem a notificação de incidentes na NIS2?' },
]

/** Consultants, who answer the clients' questions. */
const CONSULTANT_SUGGESTIONS: readonly Suggestion[] = [
  { label: 'O que é a NIS2?' },
  { label: 'Explicar os riscos altos' },
  { label: 'O que tem de constar numa política de segurança?' },
  { label: 'Que prazos tem a notificação de incidentes na NIS2?' },
]

export function suggestionsFor(isConsultant: boolean): readonly Suggestion[] {
  return isConsultant ? CONSULTANT_SUGGESTIONS : CLIENT_SUGGESTIONS
}
