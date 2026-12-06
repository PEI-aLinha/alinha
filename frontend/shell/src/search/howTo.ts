import { primaryRole } from '../session/permissions'

export type Guide = readonly [question: string, answer: string]

const RESPONSIBLE: Guide[] = [
  ['Como respondo à avaliação?', 'Em Avaliação, abra a próxima pergunta. A resposta fica guardada quando passa à seguinte. Se não souber, deixe-a por responder e volte depois.'],
  ['Como peço ajuda a um técnico?', 'Numa pergunta técnica, escolha delegar. O técnico recebe uma tarefa e só vê essa pergunta.'],
  ['Porque não posso alterar o plano de ação?', 'Depois de aprovado, o plano de ação e os riscos ficam só para leitura. Para mudar alguma coisa, fale com a equipa de consultoria.'],
]
const ANALYST: Guide[] = [
  ['Como respondo a uma pergunta?', 'Em As minhas tarefas, escolha responder. Se não tiver como confirmar, indique que não sabe: quem lhe pediu decide.'],
  ['Posso ver o resto da avaliação?', 'Não. Vê só o que lhe foi pedido. O resto continua com o responsável.'],
]
const CONSULTANT: Guide[] = [
  ['Como encontro um cliente?', 'Use a pesquisa e escreva parte do nome, com ou sem acentos.'],
  ['Quando posso aprovar o plano de ação?', 'Depois de o cliente submeter a avaliação. Antes de aprovar, ligue os riscos altos a uma ação.'],
]

const GUIDES = { consultant: CONSULTANT, responsible: RESPONSIBLE, analyst: ANALYST }

/** The «Como fazer» entries for what the person does, from their roles. */
export function guidesFor(roles: readonly string[]): readonly Guide[] {
  const role = primaryRole(roles)
  return role && role !== 'registrant' ? GUIDES[role] : []
}
