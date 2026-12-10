export interface Suggestion {
  label: string
  /** Opens the guided policy draft (RF23) instead of asking the assistant. */
  policy?: boolean
}

export const GREETING =
  'Olá! Sou o assistente da aLinha. Posso responder a perguntas sobre a NIS2, orientá-lo na plataforma, preparar operações para si confirmar (como registar um ativo) e indicar-lhe o e-mail da equipa de consultoria quando precisar de uma pessoa.'

/** The SME's responsible person and analysts. */
const CLIENT_SUGGESTIONS: readonly Suggestion[] = [
  { label: 'O que é a NIS2?' },
  { label: 'Registar um ativo' },
  { label: 'Redigir uma política', policy: true },
  { label: 'Onde vejo as minhas tarefas?' },
]

/** Consultants, who answer the clients' questions. */
const CONSULTANT_SUGGESTIONS: readonly Suggestion[] = [
  { label: 'O que é a NIS2?' },
  { label: 'Registar um risco' },
  { label: 'O que tem de constar numa política de segurança?' },
  { label: 'Que prazos tem a notificação de incidentes na NIS2?' },
]

export function suggestionsFor(isConsultant: boolean): readonly Suggestion[] {
  return isConsultant ? CONSULTANT_SUGGESTIONS : CLIENT_SUGGESTIONS
}
