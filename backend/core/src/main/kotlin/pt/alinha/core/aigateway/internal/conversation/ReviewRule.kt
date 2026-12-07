package pt.alinha.core.aigateway.internal.conversation

/**
 * Which replies wait for the consultant before the client reads them (ADR 0016): every reply in a policy draft, and
 * a reply to a request to write a document — a policy, a letter or notification to the CNPD, a report, a template.
 * A deterministic rule on what the person asked, never the AI's own judgement.
 *
 * It is one layer of several: the question prompt (`question.v4`) also refuses to write documents in a question
 * conversation, and points to the policy-draft flow. So the rule leans to holding:
 * - a write intent (an imperative or a request: «escreve», «prepara», «preciso de», «draft», «write»…) followed by a
 *   document noun, in Portuguese or English;
 * - a noun that is a draft by itself («rascunho», «minuta», «template», «draft»);
 * - any follow-up to a held request («faz isso», «agora em formato formal»): the previous question decides too.
 *
 * A question about a document is not a request for one: «Quando tenho de fazer a notificação de um incidente?» is
 * answered at once.
 */
object ReviewRule {
    private const val WORD = "[\\p{L}\\p{N}'’-]+"
    private const val GAP = "(?:[^\\p{L}\\p{N}]+$WORD){0,5}?[^\\p{L}\\p{N}]+"

    private const val WRITE_INTENT =
        "escreve|escreva|escrevam|redige|redija|prepara|prepare|elabora|elabore|faz|faça|faca|cria|crie|gera|gere|" +
            "produz|produza|compõe|componha|dá-me|da-me|dê-me|de-me|manda-me|envia-me|" +
            "preciso\\s+de|precisava\\s+de|quero|queria|gostaria\\s+de|" +
            "(?:podes|pode|consegues|consegue|poderia|podia|ajuda-me\\s+a|ajude-me\\s+a)\\s+" +
            "(?:me\\s+)?(?:escrever|redigir|preparar|elaborar|fazer|criar|gerar)|" +
            "draft|write|prepare|create|compose|produce|generate|give\\s+me"

    private const val DOCUMENT =
        "política|politica|políticas|politicas|carta|cartas|comunicação|comunicacao|notificação|notificacao|" +
            "relatório|relatorio|plano|procedimento|documento|texto|e-?mail|aviso|modelo|minuta|rascunho|template|" +
            "declaração|declaracao|regulamento|contrato|cláusula|clausula|resposta\\s+à|resposta\\s+a|" +
            "policy|policies|letter|notice|notification|report|plan|procedure|document|template|email|statement"

    private val DRAFT_REQUEST = Regex(
        "(?<![\\p{L}\\p{N}])(?:$WRITE_INTENT)$GAP(?:$DOCUMENT)(?![\\p{L}\\p{N}])",
        setOf(RegexOption.IGNORE_CASE),
    )

    /** Nouns that name a draft by themselves: asking for one is asking for a document. */
    private val DRAFT_NOUN = Regex(
        "(?<![\\p{L}\\p{N}])(?:rascunho|minuta|template|draft)(?![\\p{L}\\p{N}])",
        RegexOption.IGNORE_CASE,
    )

    /** Whether [question] asks for a document to be written. */
    fun isDraftRequest(question: String): Boolean =
        DRAFT_REQUEST.containsMatchIn(question) || DRAFT_NOUN.containsMatchIn(question)

    /**
     * Whether the reply to [question] waits for the consultant. [previousQuestion] is the person's question before
     * this one in the same conversation, if any: a follow-up to a draft request is held too.
     */
    fun holdsReply(kind: ConversationKind, question: String, previousQuestion: String? = null): Boolean =
        kind == ConversationKind.POLICY_DRAFT ||
            isDraftRequest(question) ||
            (previousQuestion != null && isDraftRequest(previousQuestion))
}
