package pt.alinha.core.aigateway.internal

import org.springframework.stereotype.Component
import pt.alinha.core.aigateway.AiDraft
import pt.alinha.core.aigateway.AiDraftItem
import pt.alinha.core.aigateway.AiDraftRejectedException
import pt.alinha.core.aigateway.AiDraftRejection
import pt.alinha.core.aigateway.AiTask
import java.time.OffsetDateTime

/**
 * Checks the AI Service's answer before it is trusted (#33): it is a separate process, and its text comes from an LLM.
 * The AI Service checks the items too, but its answer is untrusted until the core has checked it. In order:
 * - the AI-generated label, then the contract;
 * - the sources: there is at least one, each is a known legislation reference, and each is cited in the text in
 *   brackets;
 * - the items: one per action sent, each exactly once; ranks 1..n without ties for a ranked task, none otherwise; each
 *   item's sources known and cited in its own rationale.
 *
 * Unknown response fields are ignored (contract v1).
 */
@Component
class AiOutputChecks(
    private val validator: AiContractValidator,
    private val known: KnownSources,
) {
    fun check(body: Map<String, Any?>, task: AiTask, actionIds: List<String>): AiDraft {
        if (body["aiGenerated"] != true) reject(AiDraftRejection.NOT_LABELLED)
        try {
            validator.validate("AiDraft", body)
        } catch (_: IllegalArgumentException) {
            reject(AiDraftRejection.INVALID_FORMAT)
        }

        val text = body["text"] as String
        val sources = strings(body["sources"])
        if (sources.isEmpty()) reject(AiDraftRejection.NO_SOURCES)
        checkCited(sources, text)

        val items = items(body["items"])
        checkItems(items, task, actionIds)
        items.forEach { checkCited(it.sources, it.rationale) }

        return AiDraft(
            text = text,
            model = body["model"] as String,
            promptVersion = body["promptVersion"] as String,
            sources = sources,
            generatedAt = OffsetDateTime.parse(body["generatedAt"] as String).toInstant(),
            items = if (task.ranked) items.sortedBy { it.rank } else items,
        )
    }

    /** Every source known, and cited in [text] in brackets. */
    private fun checkCited(sources: List<String>, text: String) {
        if (!sources.all(known::contains)) reject(AiDraftRejection.UNKNOWN_SOURCE)
        val cited = citations(text)
        if (!sources.all { normaliseReference(it) in cited }) reject(AiDraftRejection.SOURCE_NOT_CITED)
    }

    private fun checkItems(items: List<AiDraftItem>, task: AiTask, actionIds: List<String>) {
        val received = items.map { it.actionId }
        if (received.size != actionIds.size || received.toSet() != actionIds.toSet()) {
            reject(AiDraftRejection.ITEMS_MISMATCH)
        }
        val ranks = items.map { it.rank }
        val ranksOk = if (task.ranked) ranks.sortedBy { it ?: 0 } == (1..items.size).toList() else ranks.all { it == null }
        if (!ranksOk) reject(AiDraftRejection.ITEMS_MISMATCH)
    }

    /** [value] has passed the contract's AiDraft schema, so every item has its required fields with their types. */
    @Suppress("UNCHECKED_CAST")
    private fun items(value: Any?): List<AiDraftItem> = (value as List<Map<String, Any?>>?).orEmpty().map { item ->
        AiDraftItem(
            actionId = item["actionId"] as String,
            rank = (item["rank"] as Number?)?.toInt(),
            rationale = item["rationale"] as String,
            sources = strings(item["sources"]),
        )
    }

    private fun strings(value: Any?): List<String> = (value as List<*>).map { it as String }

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
