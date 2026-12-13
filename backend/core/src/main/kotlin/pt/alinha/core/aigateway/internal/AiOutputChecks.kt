package pt.alinha.core.aigateway.internal

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import pt.alinha.core.aigateway.AiDraft
import pt.alinha.core.aigateway.AiDraftItem
import pt.alinha.core.aigateway.AiDraftRejectedException
import pt.alinha.core.aigateway.AiDraftRejection
import pt.alinha.core.aigateway.AiOrganizationSource
import pt.alinha.core.aigateway.AiRiskScenario
import pt.alinha.core.aigateway.AnswerKind
import pt.alinha.core.aigateway.HandoffReason
import pt.alinha.core.aigateway.HandoffSignal
import java.time.Instant

/**
 * Checks the AI Service's answer before it is trusted (#33): it is a separate process, and its text comes from an LLM.
 * In order: the AI-generated label, the contract, then the sources — there is at least one (free text only, see
 * [check]), each is a known legislation reference, each is cited in the text in brackets, and every bracketed citation
 * shaped like a legal reference (see [looksLikeReference]) is one of the sources, the text of a Markdown link included
 * (`[Lei 99/2099](url)` would still show a made-up reference). The same holds for each item's rationale. Other
 * brackets — a placeholder (`[Nome da empresa]`), a numbered note (`[1]`), a date (`[até 06/2026]`), a checklist box
 * (`[ ]`, `[x]`) or a link text that is not a reference — are left alone: refusing them would throw away a good draft.
 * A link's text never counts as citing a source. Same rules as the AI Service's `cited_references` and
 * `invented_citations`.
 * Unknown response fields are ignored (contract v1). Each refusal is logged with its reason only.
 *
 * [allowNotAnswered] is true only for the question task (FR21), whose answer says "not answered" with no sources;
 * a roadmap draft has no such outcome, so the flag is ignored there and a source-less draft stays a failure. For the
 * same task, an answer the service declares `guidance` or `conversation` (RF21 as amended, ADR 0019) may cite nothing:
 * it is the only uncited answer accepted, and a `guidance` one must still make no legal claim.
 */
@Component
class AiOutputChecks(
    private val validator: AiContractValidator,
    private val known: KnownSources,
) {
    /**
     * [actionIds]: for a structured task, the ids sent in `context.actions`: the answer's items must name each exactly
     * once, and no other. Null for a free-text draft, which must have no items.
     * [ranked]: the items must carry the ranks 1..n without ties; otherwise no rank at all.
     *
     * A free-text draft must cite at least one source (NO_SOURCES). A structured one may cite none: its prompt allows
     * "the platform's legislation does not cover it", and a catalogue whose references are not in the knowledge index
     * (SOC-CMM) would otherwise always be refused. Whatever it does cite must still be a listed, known source.
     *
     * [allowNotAnswered]: true only for the question task (FR21), whose answer may say "not answered" with no sources.
     *
     * [organizationSections]: the organization sections the request sent (`untrusted.organization`, id -> label, ADR
     * 0017). Each `organizationSources` entry must name one of them and be cited in the text as `[org:<id>]`, and every
     * `[org:...]` cited must be listed: an unknown id is refused like an unknown legislation reference. A question
     * answered from the organization's data alone may cite no legislation.
     */
    fun check(
        body: Map<String, Any?>,
        actionIds: Collection<String>? = null,
        ranked: Boolean = true,
        allowNotAnswered: Boolean = false,
        organizationSections: Map<String, String> = emptyMap(),
    ): AiDraft {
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
        val organizationIds = organizationIdsOf(body)
        if (allowNotAnswered && body["notAnswered"] == true) {
            if (sources.isNotEmpty() || organizationIds.isNotEmpty() || text.isBlank()) reject(body, AiDraftRejection.INVALID_FORMAT)
            return AiDraft(
                text = text,
                model = body["model"] as String,
                promptVersion = body["promptVersion"] as String,
                sources = sources,
                generatedAt = Instant.parse(body["generatedAt"] as String),
                notAnswered = true,
                handoff = handoffOf(body),
            )
        }

        // The kind is derived here from what the answer really cites, as the AI Service does: a declared `guidance` or
        // `conversation` counts only when nothing is cited, and only for the question task.
        val declared = AnswerKind.of(body["answerKind"] as? String)
        val uncited = sources.isEmpty() && organizationIds.isEmpty()
        val uncitedKind = declared.takeIf { allowNotAnswered && uncited && (it == AnswerKind.GUIDANCE || it == AnswerKind.CONVERSATION) }
        if (uncited && actionIds == null && uncitedKind == null) reject(body, AiDraftRejection.NO_SOURCES)
        // Guidance is general good practice: it makes no claim about the law (same rule as `makes_uncited_legal_claim`).
        if (uncitedKind == AnswerKind.GUIDANCE && makesUncitedLegalClaim(text)) reject(body, AiDraftRejection.LEGAL_CLAIM_NOT_CITED)
        // Facts about the company need no legislation; a statement about the law does (same rule as the AI Service's
        // `makes_uncited_legal_claim`).
        if (sources.isEmpty() && organizationIds.isNotEmpty() && makesUncitedLegalClaim(text)) {
            reject(body, AiDraftRejection.LEGAL_CLAIM_NOT_CITED)
        }
        if (!sources.all(known::contains)) reject(body, AiDraftRejection.UNKNOWN_SOURCE)
        if (!organizationIds.all { it in organizationSections }) reject(body, AiDraftRejection.UNKNOWN_SOURCE)
        val cited = citations(text)
        if (!sources.all { normaliseReference(it) in cited }) reject(body, AiDraftRejection.SOURCE_NOT_CITED)
        if (!organizationIds.all { normaliseReference(it) in cited }) reject(body, AiDraftRejection.SOURCE_NOT_CITED)
        // An `[org:...]` the answer cites must be one it lists, so none is made up.
        val listedOrganization = organizationIds.map(::normaliseReference).toSet()
        if ((cited + linkTexts(text)).any { it.startsWith(ORGANIZATION_PREFIX) && it !in listedOrganization }) {
            reject(body, AiDraftRejection.CITATION_NOT_A_SOURCE)
        }
        // Every reference cited must be a source, so none is made up or slipped past the known list (alinha#237).
        val listed = sources.map(::normaliseReference).toSet()
        if ((cited + linkTexts(text)).any { looksLikeReference(it) && it !in listed }) {
            reject(body, AiDraftRejection.CITATION_NOT_A_SOURCE)
        }

        val items = itemsOf(body)
        // Item sources and bracketed references in a rationale follow the same rule as the text (alinha#237).
        if (items.any { item -> cites(item, listed) }) reject(body, AiDraftRejection.CITATION_NOT_A_SOURCE)
        // One item per action sent, each once, and no other: a free-text draft has no items.
        if (items.map { it.actionId }.sorted() != actionIds.orEmpty().sorted()) reject(body, AiDraftRejection.INVALID_FORMAT)
        val ranks = items.mapNotNull { it.rank }.sorted()
        if (ranks != if (ranked) (1..items.size).toList() else emptyList()) reject(body, AiDraftRejection.INVALID_FORMAT)

        return AiDraft(
            text = text,
            items = java.util.List.copyOf(items),
            model = body["model"] as String,
            promptVersion = body["promptVersion"] as String,
            sources = java.util.List.copyOf(sources), // what was checked is what gets recorded
            generatedAt = Instant.parse(body["generatedAt"] as String),
            // The label is the core's own, from the request: never what the AI Service says it is.
            organizationSources = organizationIds.map { AiOrganizationSource(it, organizationSections.getValue(it)) },
            answerKind = if (!allowNotAnswered) null else when {
                sources.isNotEmpty() -> AnswerKind.LEGAL
                organizationIds.isNotEmpty() -> AnswerKind.ORGANIZATION
                else -> uncitedKind
            },
            handoff = handoffOf(body),
        )
    }

    /**
     * The risk-scenario task: a proposal that cites nothing, so none of [check]'s source rules apply. Refused when it is not
     * labelled AI-generated, breaks the contract, carries sources, items or a citation shaped like a legal reference (the
     * proposal reads the risk's own data, never legislation), or has no scenario, a minimum above the maximum, or a blank text.
     * The amounts are the model's estimates: the check is only that they are whole euros in the contract's range.
     */
    fun checkRiskScenario(body: Map<String, Any?>): AiDraft {
        if (body["aiGenerated"] != true) reject(body, AiDraftRejection.NOT_LABELLED)
        try {
            validator.validate("AiDraft", body)
        } catch (_: IllegalArgumentException) {
            reject(body, AiDraftRejection.INVALID_FORMAT)
        }
        val raw = body["riskScenario"] as? Map<*, *> ?: reject(body, AiDraftRejection.INVALID_FORMAT)
        val proposal = AiRiskScenario(
            scenario = (raw["scenario"] as String).trim(),
            impactMinEur = (raw["impactMinEur"] as Number).toLong(),
            impactMaxEur = (raw["impactMaxEur"] as Number).toLong(),
            mitigation = (raw["mitigation"] as String).trim(),
            mitigationCostEur = (raw["mitigationCostEur"] as Number).toLong(),
        )
        val uncited = (body["sources"] as List<*>).isEmpty() && organizationIdsOf(body).isEmpty() && itemsOf(body).isEmpty()
        if (!uncited) reject(body, AiDraftRejection.INVALID_FORMAT)
        if (proposal.scenario.isEmpty() || proposal.mitigation.isEmpty() || proposal.impactMinEur > proposal.impactMaxEur) {
            reject(body, AiDraftRejection.INVALID_FORMAT)
        }
        val shown = listOf(body["text"] as String, proposal.scenario, proposal.mitigation)
        if (shown.any { text -> (citations(text) + linkTexts(text)).any(::looksLikeReference) }) {
            reject(body, AiDraftRejection.CITATION_NOT_A_SOURCE)
        }
        return AiDraft(
            text = body["text"] as String,
            model = body["model"] as String,
            promptVersion = body["promptVersion"] as String,
            sources = emptyList(),
            generatedAt = Instant.parse(body["generatedAt"] as String),
            riskScenario = proposal,
        )
    }

    /** `handoff` (contract: `{suggested, reason}`), already shaped by the schema; an unknown reason is ignored. */
    private fun handoffOf(body: Map<String, Any?>): HandoffSignal? {
        val raw = body["handoff"] as? Map<*, *> ?: return null
        val reason = HandoffReason.of(raw["reason"] as? String) ?: return null
        return HandoffSignal(raw["suggested"] == true, reason)
    }

    /** The ids of `organizationSources` (contract: `{kind: organization, id, label?}`), each once. */
    private fun organizationIdsOf(body: Map<String, Any?>): List<String> =
        (body["organizationSources"] as List<*>?).orEmpty()
            .map { ((it as Map<*, *>)["id"] as String) }
            .distinct()

    /** [body] has passed the contract's schema, so every item has its fields with their types. */
    private fun itemsOf(body: Map<String, Any?>): List<AiDraftItem> =
        (body["items"] as List<*>?).orEmpty().map { raw ->
            val item = raw as Map<*, *>
            AiDraftItem(
                actionId = item["actionId"] as String,
                rank = (item["rank"] as Number?)?.toInt(),
                rationale = item["rationale"] as String,
                sources = java.util.List.copyOf((item["sources"] as List<*>).map { it as String }),
            )
        }

    /**
     * Whether [item] names or cites a reference that is not one of the draft's [listed] sources: in its sources, in a
     * bracket of its rationale, or as the text of a Markdown link in it (same rule as the draft's text).
     */
    private fun cites(item: AiDraftItem, listed: Set<String>): Boolean =
        item.sources.any { normaliseReference(it) !in listed } ||
            (citations(item.rationale) + linkTexts(item.rationale)).any { looksLikeReference(it) && it !in listed }

    /** Never the draft or the validator's message in the exception or the log: the reason and the provenance only. */
    private fun reject(body: Map<String, Any?>, reason: AiDraftRejection): Nothing {
        log.warn("AI draft rejected: {}", reason)
        throw AiDraftRejectedException(reason, body["model"] as? String, body["promptVersion"] as? String)
    }

    private companion object {
        const val ORGANIZATION_PREFIX = OrganizationContextCollector.SOURCE_PREFIX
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

/**
 * What makes a text a legal statement: an article or act, an obligation, a prohibition, a penalty or a deadline. Naming a
 * law, thanking or an undated "prazo" is not one. Same pattern as the AI Service's `_LEGAL_MARKER`.
 */
private val LEGAL_MARKER = Regex(
    "(?<![\\p{L}\\p{N}_])(?:" +
        "art\\.\\s*\\d+|artigos?\\s+\\d+|anexos?\\s+(?:[ivx]+|\\d+)|" +
        "(?:lei|dl|decreto(?:-lei)?|regulamento|diretiva|portaria)[^/\\d.!?]{0,30}(?:\\.\\s*[º°]\\s*)?\\d{1,6}/\\d{2,4}|" +
        "obrigatóri[oa]s?|obrigatoriedade|obrigação|obrigações|obriga|obrigam|" +
        "obrigad[oa]s?\\s+(?:por\\s+lei|a\\s+\\p{L}+r(?:-\\p{L}+)?)|" +
        "exige|exigem|exigid[oa]s?|proibid[oa]s?|proíbem?|coimas?|multas?|sanção|sanções|" +
        "(?:a lei|o decreto-lei|o regulamento|a diretiva|o rgpd|o gdpr|a nis\\s?2|o ai act)\\s+" +
        "(?:diz|prevê|determina|impõe|estabelece|permite|requer)|" +
        "(?:em|de|até)\\s+\\d+\\s*(?:horas|dias|h)" +
        ")(?![\\p{L}\\p{N}_])",
    RegexOption.IGNORE_CASE,
)

/** Whether [text], its bracketed citations left out, speaks of the law. */
internal fun makesUncitedLegalClaim(text: String): Boolean = LEGAL_MARKER.containsMatchIn(CITATION.replace(text, " "))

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
