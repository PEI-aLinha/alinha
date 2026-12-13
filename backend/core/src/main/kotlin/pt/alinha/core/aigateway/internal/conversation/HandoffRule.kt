package pt.alinha.core.aigateway.internal.conversation

import pt.alinha.core.aigateway.AnswerKind
import pt.alinha.core.aigateway.HandoffReason
import pt.alinha.core.aigateway.HandoffSignal
import java.text.Normalizer

/**
 * Whether a message asks for a person (ADR 0018): "quero falar com um consultor", "passa isto ao consultor". Decided
 * here with a few deterministic rules, on the text without accents or case, so the AI is never called to guess it and
 * the person always gets a consultant when they ask. The AI Service has its own rule for the same wording
 * (`handoff.reason = requested`, `assistant.py`); this one is the core's, so a person is never left to the model. The two
 * lists of wording are kept in step: `HandoffRuleTest` and the AI Service's `tests/test_assistant.py` hold the same phrases.
 * The other handoff reasons (`sensitive_topic` and the rest) are only suggestions and are decided by the AI Service alone.
 *
 * A question about a consultant ("o que faz um consultor?") or advice on whether to see one ("devo falar com um
 * consultor?") is not a request.
 */
object HandoffRule {
    private const val WHO = "(?:meu |minha |nosso |nossa )?(?:consultor(?:a|es|as)?|humano|humana|pessoa(?! (?:responsavel|designada))|alguem|tecnico|tecnica|equipa(?: de consultoria)?)"
    private const val ARTICLE = "(?:um |uma |o |a )?"

    private val REQUEST = listOf(
        // "quero falar com um consultor", "posso falar com a equipa", "falar com uma pessoa"
        Regex("\\b(?:falar|conversar|contactar|contatar|ligar) (?:com|a|para) $ARTICLE$WHO\\b"),
        // "quero um consultor", "preciso de um consultor", "quero atendimento humano"
        Regex("\\b(?:quero|queria|gostava de ter|preciso de|precisava de|necessito de) $ARTICLE$WHO\\b"),
        Regex("\\b(?:quero|queria|preciso de|precisava de) (?:de )?atendimento humano\\b"),
        // "passa isto ao consultor", "passar a conversa para o consultor", "passem-me para um consultor",
        // "passa-me a alguém da equipa", "transfere-me para um consultor"
        Regex("\\b(?:passa|passar|passe|passem|transfere|transferir|transfira|transfiram)(?:-me)?(?: (?:isto|isso|a conversa|esta conversa|a minha conversa))? (?:ao|a|para o|para a|para um|para uma|a um|a uma) $ARTICLE$WHO\\b"),
        // "chama um consultor", "chamar o consultor"
        Regex("\\bchama(?:r|m)? $ARTICLE$WHO\\b"),
        // "encaminha isto para o consultor", "encaminhe para a equipa"
        Regex("\\bencaminh(?:a|ar|e|em)\\b.{0,30}\\b(?:para|ao|a) $ARTICLE$WHO\\b"),
    )

    /** Starts as advice-seeking, not as a request: "devo falar com um consultor?" */
    private val ADVICE = Regex("^(?:sera que )?(?:devo|deverei|devemos|e necessario|tenho de|temos de|e obrigatorio) ")

    /**
     * The words the rules above hang on. A token one or two edits away ("consult", "cosultr", "falat") is read as the
     * word: people type fast, and a request for a person must never be missed over a typo. The AI Service has the same
     * list (`assistant.py`, `_VOCABULARY`).
     */
    private val VOCABULARY = listOf(
        "consultor", "consultora", "consultores", "consultoras", "humano", "humana", "tecnico", "tecnica",
        "falar", "conversar", "contactar", "contatar", "quero", "queria", "preciso", "precisava", "passar", "transferir",
    )

    /** Real words one edit from a vocabulary word: never corrected. */
    private val KNOWN_WORDS = setOf("consultoria", "consultorias", "consultorio", "consultorios", "tecnicas", "humanos", "humanas", "pessoal")
    private const val MIN_FUZZY_LENGTH = 4
    private const val LONG_WORD = 7

    internal fun canonicalWords(plain: String): String = plain.split(' ').joinToString(" ") { token ->
        if (token.length < MIN_FUZZY_LENGTH || token in VOCABULARY || token in KNOWN_WORDS) return@joinToString token
        val limit = if (token.length >= LONG_WORD) 2 else 1
        VOCABULARY
            .filter { it[0] == token[0] }
            .map { it to editDistance(token, it, limit) }
            .filter { (_, distance) -> distance <= limit }
            .minByOrNull { (_, distance) -> distance }
            ?.first ?: token
    }

    /** Levenshtein distance, giving up (returning `limit + 1`) once it must exceed [limit]. */
    private fun editDistance(a: String, b: String, limit: Int): Int {
        if (kotlin.math.abs(a.length - b.length) > limit) return limit + 1
        var previous = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val current = IntArray(b.length + 1)
            current[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                current[j] = minOf(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + cost)
            }
            if (current.min() > limit) return limit + 1
            previous = current
        }
        return previous[b.length]
    }

    fun asksForPerson(text: String): Boolean {
        val plain = canonicalWords(normalise(text))
        if (ADVICE.containsMatchIn(plain)) return false
        return REQUEST.any { it.containsMatchIn(plain) }
    }

    internal fun plain(text: String): String = normalise(text)

    private fun normalise(text: String): String =
        Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "").replace(Regex("\\s+"), " ").trim()
}

/**
 * When the core hands a conversation off by itself, from the AI Service's deterministic signal (ADR 0025). Stricter than
 * the signal: a greeting, thanks or a very short message never hands off, and the signal must fit the answer it came with
 * (`out_of_scope` only for a real non-answer, `low_confidence` only for a legal answer, `requested` when the person asked), so a stray flag is not enough.
 */
object AutoHandoffRule {
    /** Fewer letters than this is never a question ("ok", "sim", "não"). */
    const val MIN_LETTERS = 4
    /** A pleasantry with more words than this is a real message that merely starts politely. */
    const val MAX_PLEASANTRY_WORDS = 4

    private val PLEASANTRIES = listOf(
        "ola", "oi", "boas", "viva", "bom dia", "boa tarde", "boa noite", "obrigado", "obrigada", "muito obrigado",
        "muito obrigada", "agradeco", "valeu", "ok", "okay", "esta bem", "certo", "perfeito", "entendido", "percebi",
        "sim", "nao", "claro", "tchau", "adeus", "ate logo", "ate ja",
    )

    fun isPleasantryOrTooShort(text: String): Boolean {
        val plain = HandoffRule.plain(text).replace(Regex("[^a-z0-9 ]"), " ").replace(Regex("\\s+"), " ").trim()
        if (plain.count { it.isLetter() } < MIN_LETTERS) return true
        if (plain.split(' ').size > MAX_PLEASANTRY_WORDS) return false
        return PLEASANTRIES.any { plain == it || plain.startsWith("$it ") }
    }

    private val ANNOUNCEMENT = Regex("\\bvou passar (?:a|esta) conversa\\b|\\bvao responder-lhe aqui no chat\\b")

    /** Whether [answer] says the conversation is being handed to the team (the platform's own sentence), not offers to. */
    fun announcesHandoff(answer: String): Boolean = ANNOUNCEMENT.containsMatchIn(HandoffRule.plain(answer))

    /** The reason to hand off by itself, or null: only for [OUT_OF_SCOPE] a non-answer, for [LOW_CONFIDENCE] a legal answer. */
    fun reasonFor(text: String, signal: HandoffSignal?, notAnswered: Boolean, kind: AnswerKind?, answer: String? = null): HandoffReason? {
        if (signal == null || !signal.suggested || isPleasantryOrTooShort(text)) return null
        return when (signal.reason) {
            HandoffReason.OUT_OF_SCOPE -> signal.reason.takeIf { notAnswered }
            HandoffReason.LOW_CONFIDENCE ->
                signal.reason.takeIf { !notAnswered && kind == AnswerKind.LEGAL }
            // The answer tells the person the conversation goes to the team: then it must. A bare flag on an ordinary answer
            // is still only a suggestion.
            HandoffReason.REQUESTED -> signal.reason.takeIf { answer != null && announcesHandoff(answer) }
            else -> null
        }
    }
}
