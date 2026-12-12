import { BookOpen, Box, ClipboardCheck, ClipboardList, Clock, FileSearch, Grid3x3, ListChecks, PenLine, Route, SearchCheck, Users, type LucideIcon } from 'lucide-react'

export interface Suggestion {
  label: string
  /** The short title on the landing's floating card; the full label is still what is asked. */
  short?: string
  icon: LucideIcon
  /** Opens the guided policy draft (RF23) instead of asking the assistant. */
  policy?: boolean
}

/**
 * Who the assistant is talking to and where, which decides its greeting and its suggested questions. The core derives the
 * same split from the token for the model (`context.assistant.role` and `area`): this one only shapes the chat's words.
 * - `client`: the Designated Officer of an SME.
 * - `technical`: its IT team (the analyst).
 * - `consultant`: a consultant inside one client organization (`/portfolio/:org/...`).
 * - `portfolio`: a consultant on the portfolio list, where no organization is open.
 */
export type Audience = 'client' | 'technical' | 'consultant' | 'portfolio'

interface AudienceInput {
  roles: readonly string[]
  /** `can('conversation', 'review')`: only the consultant holds it. */
  canReview: boolean
  /** An organization is open (the consultant is inside a client, or the person is in their own one). */
  hasOrganization: boolean
}

export function audienceOf({ roles, canReview, hasOrganization }: AudienceInput): Audience {
  if (canReview || roles.includes('consultant')) return hasOrganization ? 'consultant' : 'portfolio'
  // A person who is both the Designated Officer and an analyst gets the wider view, the Designated Officer's.
  if (roles.includes('analyst') && !roles.includes('responsible')) return 'technical'
  return 'client'
}

const GREETINGS: Record<Audience, string> = {
  client: 'Sou o assistente da aLinha. Tiro dúvidas sobre a NIS2, mostro o que falta fazer e, se precisar, chamo a equipa de consultoria.',
  technical: 'Sou o assistente da aLinha. Ajudo com as suas tarefas e com os ativos. Para riscos e resultados, fale com o Responsável.',
  consultant: 'Sou o assistente da aLinha. Resumo este cliente e preparo rascunhos para si editar. Nada é enviado por mim.',
  portfolio: 'Sou o assistente da aLinha. Ajudo a decidir por onde começar. Para falar de um cliente, abra a organização.',
}

export const greetingFor = (audience: Audience): string => GREETINGS[audience]

const SUGGESTIONS: Record<Audience, readonly Suggestion[]> = {
  client: [
    { label: 'O que me falta fazer?', short: 'Próximas ações', icon: ListChecks },
    { label: 'Em que ponto está a avaliação?', short: 'Estado da avaliação', icon: ClipboardCheck },
    { label: 'Que ativos tenho de registar?', short: 'Registar um ativo', icon: Box },
    { label: 'O que é a NIS2?', short: 'Perceber a NIS2', icon: BookOpen },
    { label: 'Redigir uma política', icon: PenLine, policy: true },
  ],
  technical: [
    { label: 'As minhas tarefas pendentes', short: 'Tarefas pendentes', icon: ClipboardList },
    { label: 'Registar um ativo', short: 'Registar um ativo', icon: Box },
    { label: 'Como classifico a criticidade de um ativo?', short: 'Classificar criticidade', icon: Grid3x3 },
    { label: 'O que é a NIS2?', icon: BookOpen },
  ],
  consultant: [
    { label: 'Resume a situação deste cliente', short: 'Situação do cliente', icon: FileSearch },
    { label: 'Que lacunas têm prioridade?', short: 'Lacunas prioritárias', icon: SearchCheck },
    { label: 'Que ações sugeres a seguir?', short: 'Próximas ações', icon: Route },
    { label: 'Há conversas à espera de revisão?', icon: Users },
  ],
  portfolio: [
    { label: 'Há conversas à espera de revisão?', short: 'Conversas à espera', icon: Users },
    { label: 'Por onde começo hoje?', short: 'Por onde começo hoje?', icon: Route },
    { label: 'O que é a NIS2?', icon: BookOpen },
    { label: 'Que prazos tem a notificação de incidentes na NIS2?', icon: Clock },
  ],
}

/** The portfolio assistant's (ADR 0028, 0030): about all the clients; for one client it prepares a proposal you confirm. */
export const PORTFOLIO_GREETING =
  'Sou o assistente da aLinha. Respondo sobre os seus clientes e preparo propostas para uma empresa, que você confirma.'

export const PORTFOLIO_SUGGESTIONS: readonly Suggestion[] = [
  { label: 'Que clientes têm conversas à espera?', short: 'Conversas à espera', icon: Users },
  { label: 'Que clientes têm mais lacunas?', short: 'Clientes com mais lacunas', icon: SearchCheck },
  { label: 'Registar um ativo numa empresa', short: 'Registar um ativo', icon: Box },
  { label: 'Pedir o plano à IA para um cliente', short: 'Plano para um cliente', icon: Route },
  { label: 'Por onde começo hoje?', short: 'Por onde começo hoje?', icon: Route },
  { label: 'O que é a NIS2?', short: 'Perceber a NIS2', icon: BookOpen },
]

export const suggestionsFor = (audience: Audience): readonly Suggestion[] => SUGGESTIONS[audience]
