/** Words a small-business owner meets in the platform, in plain language. */
export interface GlossaryEntry {
  term: string
  short: string
  example?: string
}

export const GLOSSARY: readonly GlossaryEntry[] = [
  { term: 'Ativo', short: 'Tudo o que a empresa usa e precisa de proteger: um computador, um servidor, uma aplicação, um documento importante.', example: 'O portátil da contabilidade.' },
  { term: 'Avaliação', short: 'Conjunto de perguntas sobre como a empresa protege a informação. As respostas mostram onde há falhas.' },
  { term: 'Evidência', short: 'Prova de que uma medida existe, como um documento, uma captura de ecrã ou uma verificação feita pela plataforma.' },
  { term: 'MFA', short: 'Autenticação em dois passos: além da palavra-passe, é preciso confirmar com o telemóvel.', example: 'Um código enviado por aplicação.' },
  { term: 'NIS2', short: 'Diretiva europeia que obriga muitas empresas a gerir a segurança da informação e a comunicar incidentes graves.' },
  { term: 'Plano de ação', short: 'As ações, por ordem de prioridade, para corrigir as falhas encontradas. Só é mostrado depois de a equipa de consultoria o aprovar.' },
  { term: 'QNRCS', short: 'Quadro Nacional de Referência para a Cibersegurança: lista de medidas que a plataforma usa para avaliar a empresa.' },
  { term: 'Risco', short: 'O que pode correr mal, com que probabilidade e com que impacto. Cada risco tem um nível: baixo, médio ou alto.' },
  { term: 'RGPD', short: 'Regulamento europeu que protege os dados pessoais. A plataforma só guarda os dados de que precisa.' },
]

/** Entries whose term, definition or example match every word of the query, ignoring accents. */
export function searchGlossary(query: string, matches: (text: string, query: string) => boolean): GlossaryEntry[] {
  const sorted = [...GLOSSARY].sort((a, b) => a.term.localeCompare(b.term, 'pt'))
  if (!query.trim()) return sorted
  return sorted.filter((e) => matches(`${e.term} ${e.short} ${e.example ?? ''}`, query))
}
