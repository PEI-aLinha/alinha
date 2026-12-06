package pt.alinha.core.aigateway.internal

import org.slf4j.LoggerFactory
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
 * - the sources: there is at least one, each is a known legislation reference, each is cited in the text in
 *   brackets, and every bracketed citation shaped like a legal reference (see [looksLikeReference]) is one of the
 *   sources, the text of a Markdown link included (`[Lei 99/2099](url)` would still show a made-up reference). Other
 *   brackets — a placeholder (`[Nome da empresa]`), a numbered note (`[1]`), a date (`[até 06/2026]`), a checklist box
 *   (`[ ]`, `[x]`) or a link text that is not a reference — are left alone: refusing them would throw away a good
 *   draft. A link's text never counts as citing a source. Same rules as the AI Service's `cited_references` and
 *   `invented_citations`;
 * - the items: one per action sent, each exactly once; ranks 1..n without ties for a ranked task, none otherwise; each
 *   item's sources checked the same way against its own rationale.
 *
 * Unknown response fields are ignored (contract v1). Each refusal is logged with its reason only.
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
            sources = java.util.List.copyOf(sources), // what was checked is what gets recorded
            generatedAt = OffsetDateTime.parse(body["generatedAt"] as String).toInstant(),
            items = if (task.ranked) items.sortedBy { it.rank } else items,
        )
    }

    /**
     * Every source known and cited in [text] in brackets, and every reference [text] cites one of [sources], so none
     * is made up or slipped past the known list (alinha#237).
     */
    private fun checkCited(sources: List<String>, text: String) {
        if (!sources.all(known::contains)) reject(AiDraftRejection.UNKNOWN_SOURCE)
        val cited = citations(text)
        if (!sources.all { normaliseReference(it) in cited }) reject(AiDraftRejection.SOURCE_NOT_CITED)
        val listed = sources.map(::normaliseReference).toSet()
        if ((cited + linkTexts(text)).any { looksLikeReference(it) && it !in listed }) {
            reject(AiDraftRejection.CITATION_NOT_A_SOURCE)
        }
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

    /** Never the draft or the validator's message in the exception or the log: the reason only. */
    private fun reject(reason: AiDraftRejection): Nothing {
        log.warn("AI draft rejected: {}", reason)
        throw AiDraftRejectedException(reason)
    }

    private companion object {
        val log = LoggerFactory.getLogger(AiOutputChecks::class.java)
    }
}

private val CITATION = Regex("\\[([^\\[\\]]+)]")

/** `[text](url)`: a Markdown link, whose text is not a citation. */
private val MARKDOWN_LINK = Regex("\\[([^\\[\\]]*)]\\([^()\\s]*\\)")

/**
 * An act number after the kind of act (`DL 125/2025`, `Regulamento (UE) 2016/679`, `Lei n.º 46/2018`), or an article
 * or annex: what every legal reference has and a placeholder has not. The kind of act is required so that a date such
 * as `06/2026` is not taken for an act number. Every repetition is bounded, so matching stays linear in the length of
 * a citation (LLM output): a long bracket cannot make it backtrack polynomially.
 */
private val REFERENCE_SHAPE = Regex(
    "(?<!\\p{L})(?:lei|dl|decreto(?:-lei)?|regulamento|diretiva|resolução|portaria|despacho|n\\.º)(?!\\p{L})" +
        "[^/\\d]{0,40}\\d{1,6}/\\d{2,4}" +
        "|(?<!\\p{L})(?:art\\.|artigos?(?!\\p{L})|anexos?(?!\\p{L}))",
)

/** Whether a normalised citation is shaped like a legal reference, so it must be one of the draft's sources. */
internal fun looksLikeReference(citation: String): Boolean = REFERENCE_SHAPE.containsMatchIn(citation)

/**
 * Every bracketed citation outside Markdown links, split on ";" ("[A; B]" cites A and B), normalised. Equality with a
 * source, not a substring test: "art. 27.º" must not count when only "art. 27.º, n.º 1" is cited. Same split and
 * equality as the AI Service's `cited_references`.
 */
private fun citations(text: String): Set<String> = parts(CITATION.findAll(MARKDOWN_LINK.replace(text, "$1")))

/** The text of every Markdown link, split and normalised like [citations]: it must not show a made-up reference. */
private fun linkTexts(text: String): Set<String> = parts(MARKDOWN_LINK.findAll(text))

private fun parts(matches: Sequence<MatchResult>): Set<String> =
    matches.flatMap { it.groupValues[1].split(";") }.map(::normaliseReference).toSet()
