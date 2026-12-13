
/** What `POST /api/ai/assistant/ask` answers (contracts/openapi/alinha.yaml, `AssistantAnswer`). */
export type AssistantAnswer = {
  text: string
  /** The legislation excerpts the answer cites. Empty when `notAnswered`. */
  sources: string[]
  notAnswered: boolean
  aiGenerated: true
  generatedAt: string
  /** The conversation that holds the exchange, when the host keeps it (follow-ups, taking it to the chat). */
  conversationId?: string
}

/** A section of the organization's own data an answer used (ADR 0017). */
export interface AnswerOrganizationSource {
  id: string
  label: string
}

/**
 * The legislation excerpts an assistant answer cites (RNF14), and the organization's own data it used, shown apart
 * so nobody takes a fact about the company for the law. Nothing when it cites none.
 */
export function AnswerSources({
  sources,
  organizationSources = [],
}: {
  sources: readonly string[]
  organizationSources?: readonly AnswerOrganizationSource[]
}) {
  if (sources.length === 0 && organizationSources.length === 0) return null
  return (
    <div className="flex flex-col gap-1">
      <p className="text-[0.8125rem] font-semibold text-ink-soft">Fontes</p>
      <ul aria-label="Fontes da resposta" className="list-disc pl-5 text-[0.8125rem] text-ink-soft">
        {sources.map((source) => <li key={source}>{source}</li>)}
        {organizationSources.map((source) => (
          <li key={source.id} data-kind="organization">
            <span className="font-semibold">Dados da organização:</span> {source.label}
          </li>
        ))}
      </ul>
    </div>
  )
}
