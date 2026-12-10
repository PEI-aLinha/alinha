package pt.alinha.core.aigateway.internal.conversation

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

    fun asksForPerson(text: String): Boolean {
        val plain = normalise(text)
        if (ADVICE.containsMatchIn(plain)) return false
        return REQUEST.any { it.containsMatchIn(plain) }
    }

    private fun normalise(text: String): String =
        Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "").replace(Regex("\\s+"), " ").trim()
}
