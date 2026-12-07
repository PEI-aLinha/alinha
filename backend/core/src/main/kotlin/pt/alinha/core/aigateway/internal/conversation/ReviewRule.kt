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
 * - any follow-up to a held request («faz isso», «agora em formato formal»): the previous question decides too, and
 *   while the conversation waits for review, so does the last held question.
 *
 * A question about a document is not a request for one: «Quando tenho de fazer a notificação de um incidente?» is
 * answered at once.
 */
object ReviewRule {
    /**
     * A word: letters and digits, joined by single hyphens or apostrophes («dá-me», «e-mail»). The text is first cut
     * into these words in one linear pass and rejoined with single spaces, so the patterns below only ever see
     * «word word word»: a word cannot also be read as a separator, and no pattern can backtrack catastrophically
     * on what the person typed (ReDoS).
     */
    private val WORD = Regex("[\\p{L}\\p{N}]+(?:[-'’][\\p{L}\\p{N}]+)*")

    /** Up to five words between the intent and the document, on the normalised text. */
    private const val GAP = "(?: [^ ]+){0,5}? "

    private const val WRITE_INTENT =
        "escreve|escreva|escrevam|redige|redija|prepara|prepare|elabora|elabore|faz|faça|faca|cria|crie|gera|gere|" +
            "produz|produza|compõe|componha|dá-me|da-me|dê-me|de-me|manda-me|envia-me|" +
            "preciso\\sde|precisava\\sde|quero|queria|gostaria\\sde|" +
            "(?:podes|pode|consegues|consegue|poderia|podia|ajuda-me\\sa|ajude-me\\sa)\\s" +
            "(?:me\\s)?(?:escrever|redigir|preparar|elaborar|fazer|criar|gerar)(?:-me)?|" +
            "draft|write|prepare|create|compose|produce|generate|give\\sme"

    private const val DOCUMENT =
        "política|politica|políticas|politicas|carta|cartas|comunicação|comunicacao|notificação|notificacao|" +
            "relatório|relatorio|plano|procedimento|documento|texto|e-?mail|aviso|modelo|minuta|rascunho|template|" +
            "declaração|declaracao|regulamento|contrato|cláusula|clausula|resposta\\sà|resposta\\sa|" +
            "policy|policies|letter|notice|notification|report|plan|procedure|document|template|email|statement"

    private val DRAFT_REQUEST = Regex(
        "(?<![^ ])(?:$WRITE_INTENT)(?:-(?:me|nos|lhe|lhes))?$GAP(?:$DOCUMENT)(?![^ ])",
        setOf(RegexOption.IGNORE_CASE),
    )

    /** Nouns that name a draft by themselves: asking for one is asking for a document. */
    private val DRAFT_NOUN = Regex(
        "(?<![^ ])(?:rascunho|minuta|template|draft)(?![^ ])",
        RegexOption.IGNORE_CASE,
    )

    /** Whether [question] asks for a document to be written. */
    fun isDraftRequest(question: String): Boolean {
        val words = WORD.findAll(question).joinToString(" ") { it.value }
        return DRAFT_REQUEST.containsMatchIn(words) || DRAFT_NOUN.containsMatchIn(words)
    }

    /**
     * Whether the reply to [question] waits for the consultant. [previousQuestion] is the person's question before
     * this one in the same conversation, if any: a follow-up to a draft request is held too. [awaitingReviewOf] is the
     * last held question while the conversation waits for review: a later follow-up to it is held as well, even with
     * an ordinary question in between.
     */
    fun holdsReply(
        kind: ConversationKind,
        question: String,
        previousQuestion: String? = null,
        awaitingReviewOf: String? = null,
    ): Boolean =
        kind == ConversationKind.POLICY_DRAFT ||
            isDraftRequest(question) ||
            (previousQuestion != null && isDraftRequest(previousQuestion)) ||
            (awaitingReviewOf != null && isDraftRequest(awaitingReviewOf))
}
