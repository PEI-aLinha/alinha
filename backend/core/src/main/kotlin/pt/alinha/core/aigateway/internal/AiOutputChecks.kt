package pt.alinha.core.aigateway.internal

import org.springframework.stereotype.Component
import pt.alinha.core.aigateway.AiDraft
import pt.alinha.core.aigateway.AiDraftRejectedException
import pt.alinha.core.aigateway.AiDraftRejection
import java.time.Instant

/**
 * Checks the AI Service's answer before it is trusted (#33): it is a separate process, and its text comes from an LLM.
 * In order: the AI-generated label, the contract, then the sources — there is at least one, each is a known legislation
 * reference, each is cited in the text in brackets, and every bracketed citation is one of the sources. Only a
 * checklist box (`[ ]`, `[x]`) is not read as a citation: a placeholder or a numbered note is refused, because
 * telling them apart from a made-up reference would be a guess. Unknown response fields are ignored (contract v1).
 */
@Component
class AiOutputChecks(
    private val validator: AiContractValidator,
    private val known: KnownSources,
) {
    fun check(body: Map<String, Any?>): AiDraft {
        if (body["aiGenerated"] != true) reject(AiDraftRejection.NOT_LABELLED)
        try {
            validator.validate("AiDraft", body)
        } catch (_: IllegalArgumentException) {
            reject(AiDraftRejection.INVALID_FORMAT)
        }

        val text = body["text"] as String
        val sources = (body["sources"] as List<*>).map { it as String }
        if (sources.isEmpty()) reject(AiDraftRejection.NO_SOURCES)
        if (!sources.all(known::contains)) reject(AiDraftRejection.UNKNOWN_SOURCE)
        val cited = citations(text)
        if (!sources.all { normaliseReference(it) in cited }) reject(AiDraftRejection.SOURCE_NOT_CITED)
        // Every citation must be a source, so none is made up or slipped past the known list (alinha#237).
        val listed = sources.map(::normaliseReference).toSet()
        if (!cited.all { it in listed }) reject(AiDraftRejection.CITATION_NOT_A_SOURCE)

        return AiDraft(
            text = text,
            model = body["model"] as String,
            promptVersion = body["promptVersion"] as String,
            sources = java.util.List.copyOf(sources), // what was checked is what gets recorded
            generatedAt = Instant.parse(body["generatedAt"] as String),
        )
    }

    /** Never the draft or the validator's message in the exception: the reason only. */
    private fun reject(reason: AiDraftRejection): Nothing = throw AiDraftRejectedException(reason)
}

private val CITATION = Regex("\\[([^\\[\\]]+)]")

/** What a ticked or empty checklist box leaves between the brackets, normalised. */
private val CHECKLIST_MARKS = setOf("", "x")

/**
 * Every bracketed citation, split on ";" ("[A; B]" cites A and B), normalised. Equality with a source, not a substring
 * test: "art. 27.º" must not count when only "art. 27.º, n.º 1" is cited. Same split and equality as the AI Service's
 * `cited_references`, which only picks the sources and refuses nothing.
 */
private fun citations(text: String): Set<String> =
    CITATION.findAll(text).flatMap { it.groupValues[1].split(";") }.map(::normaliseReference)
        .filterNot { it in CHECKLIST_MARKS }
        .toSet()
