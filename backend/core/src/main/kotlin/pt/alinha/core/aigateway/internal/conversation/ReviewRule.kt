package pt.alinha.core.aigateway.internal.conversation

/**
 * Which replies wait for the consultant before the client reads them (ADR 0016, as the prototype does): any reply in
 * a policy draft, and a reply to a request for a draft — a policy, an incident notification, a report to the CNPD.
 * A deterministic rule on what the person asked, never the AI's own judgement.
 */
object ReviewRule {
    private val DRAFT_REQUEST =
        Regex("rascunho|política|politica|incidente|notificação|notificacao|CNPD|relatório|relatorio", RegexOption.IGNORE_CASE)

    fun holdsReply(kind: ConversationKind, question: String): Boolean =
        kind == ConversationKind.POLICY_DRAFT || DRAFT_REQUEST.containsMatchIn(question)
}
