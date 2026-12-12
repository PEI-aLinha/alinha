package pt.alinha.core.aigateway

import pt.alinha.core.access.Permissions
import pt.alinha.pluginapi.TenantId

/**
 * A plugin's share of what the assistant knows about the organization (ADR 0017): a few facts from its own data, so
 * the assistant's answers are about this company. The core collects every bean of this type for the chat's question.
 *
 * Rules for an implementation:
 * - Read-only, and only the current tenant's data (every query filtered by tenant, RNF03): [AssistantCaller.tenant].
 * - Return null when the caller may not read the data ([AssistantCaller.can] with the permission the plugin's own
 *   endpoints require), or when there is nothing to say.
 * - Facts, not judgements: a control's status comes from the Compliance Engine or stored results (RNF05), never from
 *   an LLM. Nothing a consultant has not approved that the client may not see (RNF12).
 * - No people: no names, emails or phone numbers. The core still redacts the section (RNF13), but a plugin must not
 *   rely on that.
 * - Small: at most [AssistantContextSection.MAX_FACTS] facts. The core cuts what is longer.
 *
 * A provider that throws is skipped and logged; the answer never fails because of it.
 */
interface AssistantContextProvider {
    /** Short, stable, `[a-z][a-z0-9-]*` (e.g. `risks`): cited by the assistant as `org:<id>`. */
    val id: String

    /** What the person sees next to the answer, in European Portuguese (e.g. «Riscos»). */
    val label: String

    fun contextFor(caller: AssistantCaller): AssistantContextSection?
}

/**
 * Who is asking: the organization from the token (TenantContext), and their permissions in it. [subject] is the token's
 * `sub`, set when a tool runs (ADR 0023 amendment), for a tool that shows only what belongs to the caller (their own
 * tasks): an id to filter by, never something to show or send to the model. Null where there is no signed-in person.
 */
class AssistantCaller(val tenant: TenantId, private val permissions: Permissions, val subject: String? = null) {
    /** Whether the caller holds `resource:action`, as `@RequiresPermission` checks it. */
    fun can(resource: String, action: String): Boolean = permissions.has(resource, action)
}

/** One fact: a short label and its value, both plain text. Lists are written as text («A, B, C»). */
data class AssistantFact(val label: String, val value: String)

/** The facts one provider gives about the organization. The core sets the section's id and label from the provider. */
data class AssistantContextSection(val facts: List<AssistantFact>) {
    companion object {
        const val MAX_FACTS = 30
    }
}
