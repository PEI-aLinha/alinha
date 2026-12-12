package pt.alinha.core.aigateway

import java.time.Instant

/**
 * A plugin's share of the consultant's briefing about one client (ADR 0024): a deterministic, facts-only dossier of the
 * organization, assembled by the core for whoever holds `conversation:review`. The core collects every bean of this type.
 *
 * Rules for an implementation (the same as [AssistantContextProvider], plus):
 * - Read-only, and only the current tenant's data (every query filtered by tenant, RNF03): [AssistantCaller.tenant].
 * - Return null when the caller lacks the permission the plugin's own endpoints require ([AssistantCaller.can]), or when
 *   the tenant is not the request's. The consultant sees results and drafts the client would not see yet (RNF12): use
 *   the permission that releases them (`assessment:review`, `risk:read-draft`), exactly as the plugin's endpoint does.
 * - Facts, not judgements: counts and states from the Compliance Engine or stored records (RNF05), never from an LLM.
 * - No people: no names, emails, phone numbers or NIF. No free text the client wrote. The core redacts what it sends to
 *   the model (RNF13), but a plugin must not rely on that.
 * - [BriefingItem.route] is a path relative to the client area (`risks`), never a URL.
 * - A provider that throws is skipped and logged; the briefing never fails because of it.
 */
interface AssistantBriefingProvider {
    /** Short, stable, `[a-z][a-z0-9-]*` (e.g. `risk-assets`): the section's id. */
    val id: String

    /** Where the section goes: lower first. Sections with the same order are sorted by [id]. */
    val order: Int get() = DEFAULT_ORDER

    fun briefingFor(caller: AssistantCaller): BriefingSection?

    companion object {
        const val DEFAULT_ORDER = 100
    }
}

/** How a section reads at a glance: nothing to worry about, something to look at, or nothing there yet. */
enum class BriefingStatus(val wireName: String) { OK("ok"), ATTENTION("attention"), NONE("none") }

/** One fact of a section: a short label and its value, both plain text in European Portuguese. */
data class BriefingItem(val label: String, val value: String, val route: String? = null)

/**
 * What a section proposes the consultant does next, from its own rules (never from a model): [priority] orders the
 * proposals across sections, lower first. [route] is relative to the client area.
 */
data class BriefingAction(val label: String, val reason: String, val route: String? = null, val priority: Int = 50)

data class BriefingSection(
    val id: String,
    /** European Portuguese, e.g. «Riscos e ativos». */
    val title: String,
    val status: BriefingStatus,
    val items: List<BriefingItem>,
    val nextActions: List<BriefingAction> = emptyList(),
)

/** A step the consultant should take, ordered by the sections' rules. */
data class BriefingNextAction(val label: String, val reason: String, val route: String? = null)

/** The consultant's dossier of the current organization (ADR 0024). */
data class ClientBriefing(
    val organizationName: String,
    val generatedAt: Instant,
    val sections: List<BriefingSection>,
    val nextActions: List<BriefingNextAction>,
)
