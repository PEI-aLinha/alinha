package pt.alinha.core.aigateway.internal

import org.springframework.stereotype.Component
import pt.alinha.core.aigateway.AiDraft
import pt.alinha.core.aigateway.AiDraftRejectedException
import pt.alinha.core.aigateway.AiDraftRejection
import java.time.Instant

/**
 * Checks the AI Service's answer before it is trusted (#33): it is a separate process, and its text comes from an LLM.
 * In order: the AI-generated label, the contract, then the sources — there is at least one, each is a known legislation
 * reference, and each is cited in the text in brackets. For a question, every bracketed citation is also one of those
 * sources, so the client never reads a legal reference the platform cannot back. Unknown response fields are ignored
 * (contract v1).
 *
 * [allowNotAnswered] is true only for the question task (FR21), whose answer says "not answered" with no sources; a
 * roadmap draft has no such outcome, so the flag is ignored there and a source-less draft stays a failure.
 */
@Component
class AiOutputChecks(
    private val validator: AiContractValidator,
    private val known: KnownSources,
) {
    fun check(body: Map<String, Any?>, allowNotAnswered: Boolean): AiDraft {
        if (body["aiGenerated"] != true) reject(body, AiDraftRejection.NOT_LABELLED)
        try {
            validator.validate("AiDraft", body)
        } catch (_: IllegalArgumentException) {
            reject(body, AiDraftRejection.INVALID_FORMAT)
        }

        val text = body["text"] as String
        val sources = (body["sources"] as List<*>).map { it as String }
        // A "not sure" answer that still cites something is a guess dressed as an answer: the AI Service sends the
        // platform's own text and no sources, or it is refused.
        if (allowNotAnswered && body["notAnswered"] == true) {
            if (sources.isNotEmpty() || text.isBlank()) reject(body, AiDraftRejection.INVALID_FORMAT)
            return AiDraft(
                text = text,
                model = body["model"] as String,
                promptVersion = body["promptVersion"] as String,
                sources = sources,
                generatedAt = Instant.parse(body["generatedAt"] as String),
                notAnswered = true,
            )
        }

        if (sources.isEmpty()) reject(body, AiDraftRejection.NO_SOURCES)
        if (!sources.all(known::contains)) reject(body, AiDraftRejection.UNKNOWN_SOURCE)
        val cited = citations(text)
        val citedSources = sources.map(::normaliseReference).toSet()
        if (!citedSources.all { it in cited }) reject(body, AiDraftRejection.SOURCE_NOT_CITED)
        // A question must not show a legal reference the platform cannot back: every bracketed citation is a source.
        if (allowNotAnswered && !cited.all { it in citedSources }) reject(body, AiDraftRejection.SOURCE_NOT_CITED)

        return AiDraft(
            text = text,
            model = body["model"] as String,
            promptVersion = body["promptVersion"] as String,
            sources = sources,
            generatedAt = Instant.parse(body["generatedAt"] as String),
        )
    }

    /** Never the draft or the validator's message in the exception: the reason and the provenance only. */
    private fun reject(body: Map<String, Any?>, reason: AiDraftRejection): Nothing =
        throw AiDraftRejectedException(reason, body["model"] as? String, body["promptVersion"] as? String)
}

private val CITATION = Regex("\\[([^\\[\\]]+)]")

/**
 * Every bracketed citation, split on ";" ("[A; B]" cites A and B), normalised. Equality with a source, not a substring
 * test: "art. 27.º" must not count when only "art. 27.º, n.º 1" is cited. Same rule as the AI Service's
 * `cited_references`.
 */
private fun citations(text: String): Set<String> =
    CITATION.findAll(text).flatMap { it.groupValues[1].split(";") }.map(::normaliseReference).toSet()
