import { BookOpen, Box, ClipboardCheck, ClipboardList, Clock, FileSearch, Grid3x3, ListChecks, PenLine, Route, SearchCheck, Users, type LucideIcon } from 'lucide-react'

export interface Suggestion {
  label: string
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
  client:
    'Olá! Sou o assistente da aLinha. Posso responder a perguntas sobre a NIS2, orientá-lo na plataforma, dizer-lhe o que falta fazer, preparar operações para si confirmar (como registar um ativo) e passar a conversa à equipa de consultoria quando precisar de uma pessoa: pode falar com a equipa de consultoria aqui no chat.',
  technical:
    'Olá! Sou o assistente da aLinha. Posso ajudar com as suas tarefas, registar ativos e serviços, explicar como classificar a criticidade e responder a perguntas técnicas sobre a NIS2. Não tenho acesso aos riscos, aos resultados da avaliação nem ao roteiro: para isso, fale com o Responsável. Quando precisar de uma pessoa, pode falar com a equipa de consultoria aqui no chat.',
  consultant:
    'Olá! Sou o assistente da aLinha. Posso resumir a situação deste cliente, indicar as lacunas prioritárias e as próximas ações, e escrever rascunhos de textos para editar e enviar. Cito sempre de onde vem cada dado. Nada é enviado nem aprovado por mim.',
  portfolio:
    'Olá! Sou o assistente da aLinha. Estou na lista de clientes: posso responder a perguntas sobre a NIS2 e ajudá-lo a decidir por onde começar. Para falar de um cliente, abra a página dessa organização. Nada é enviado nem aprovado por mim.',
}

export const greetingFor = (audience: Audience): string => GREETINGS[audience]

const SUGGESTIONS: Record<Audience, readonly Suggestion[]> = {
  client: [
    { label: 'O que me falta fazer?', icon: ListChecks },
    { label: 'Em que ponto está a avaliação?', icon: ClipboardCheck },
    { label: 'Que ativos tenho de registar?', icon: Box },
    { label: 'O que é a NIS2?', icon: BookOpen },
    { label: 'Redigir uma política', icon: PenLine, policy: true },
  ],
  technical: [
    { label: 'As minhas tarefas pendentes', icon: ClipboardList },
    { label: 'Registar um ativo', icon: Box },
    { label: 'Como classifico a criticidade de um ativo?', icon: Grid3x3 },
    { label: 'O que é a NIS2?', icon: BookOpen },
  ],
  consultant: [
    { label: 'Resume a situação deste cliente', icon: FileSearch },
    { label: 'Que lacunas têm prioridade?', icon: SearchCheck },
    { label: 'Que ações sugeres a seguir?', icon: Route },
    { label: 'Há conversas à espera de revisão?', icon: Users },
  ],
  portfolio: [
    { label: 'Há conversas à espera de revisão?', icon: Users },
    { label: 'Por onde começo hoje?', icon: Route },
    { label: 'O que é a NIS2?', icon: BookOpen },
    { label: 'Que prazos tem a notificação de incidentes na NIS2?', icon: Clock },
  ],
}

export const suggestionsFor = (audience: Audience): readonly Suggestion[] => SUGGESTIONS[audience]
