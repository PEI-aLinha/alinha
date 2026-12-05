package pt.alinha.core.aigateway.internal

import org.springframework.stereotype.Component
import pt.alinha.core.aigateway.AiDraft
import pt.alinha.core.aigateway.AiDraftItem
import pt.alinha.core.aigateway.AiDraftRejectedException
import pt.alinha.core.aigateway.AiDraftRejection
import java.time.Instant

/**
 * Checks the AI Service's answer before it is trusted (#33): it is a separate process, and its text comes from an LLM.
 * In order: the AI-generated label, the contract, then the sources — there is at least one, each is a known legislation
 * reference, and each is cited in the text in brackets. Unknown response fields are ignored (contract v1).
 */
@Component
class AiOutputChecks(
    private val validator: AiContractValidator,
    private val known: KnownSources,
) {
    /** [actionIds]: the ids sent in `context.actions`; a structured answer must have each exactly once, and no other. */
    fun check(body: Map<String, Any?>, actionIds: Set<String> = emptySet()): AiDraft {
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
        // A bracketed reference the knowledge index does not have is an invented citation, listed in `sources` or not.
        if (!citations(text).all(known::contains)) reject(AiDraftRejection.UNKNOWN_SOURCE)

        val items = (body["items"] as List<*>? ?: emptyList<Any?>()).map { raw ->
            val item = raw as Map<*, *>
            val itemSources = (item["sources"] as List<*>).map { it as String }
            if (!itemSources.all(known::contains)) reject(AiDraftRejection.UNKNOWN_SOURCE)
            AiDraftItem(item["actionId"] as String, (item["rank"] as Number?)?.toInt(), item["rationale"] as String, itemSources)
        }
        if (actionIds.isNotEmpty() && items.map { it.actionId }.sorted() != actionIds.sorted()) {
            reject(AiDraftRejection.INVALID_FORMAT)
        }

        return AiDraft(
            text = text,
            items = items,
            model = body["model"] as String,
            promptVersion = body["promptVersion"] as String,
            sources = sources,
            generatedAt = Instant.parse(body["generatedAt"] as String),
        )
    }

    /** Never the draft or the validator's message in the exception: the reason only. */
    private fun reject(reason: AiDraftRejection): Nothing = throw AiDraftRejectedException(reason)
}

private val CITATION = Regex("\\[([^\\[\\]]+)]")

/**
 * Every bracketed citation, split on ";" ("[A; B]" cites A and B), normalised. Equality with a source, not a substring
 * test: "art. 27.º" must not count when only "art. 27.º, n.º 1" is cited. Same rule as the AI Service's
 * `cited_references`.
 */
private fun citations(text: String): Set<String> =
    CITATION.findAll(text).flatMap { it.groupValues[1].split(";") }.map(::normaliseReference).toSet()
