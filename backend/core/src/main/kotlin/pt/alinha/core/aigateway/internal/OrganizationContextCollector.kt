package pt.alinha.core.aigateway.internal

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import pt.alinha.core.access.Permissions
import pt.alinha.core.aigateway.AssistantCaller
import pt.alinha.core.aigateway.AssistantContextProvider
import pt.alinha.core.aigateway.AssistantContextSection
import pt.alinha.core.tenant.TenantContext
import tools.jackson.databind.json.JsonMapper

/**
 * What the assistant may know about the organization (ADR 0017): every [AssistantContextProvider]'s section for the
 * current tenant and caller, as data for `context.untrusted.organization`. A provider that fails or declines (no
 * permission, nothing to say) is skipped: the answer never fails because of it. Each section is cut to
 * [AssistantContextSection.MAX_FACTS] facts of bounded length, and sections stop once [MAX_TOTAL_BYTES] is reached.
 * Redaction (RNF13) happens afterwards, with the rest of the context, in [DefaultAiGateway].
 */
@Component
class OrganizationContextCollector(
    private val providers: List<AssistantContextProvider>,
    private val tenants: TenantContext,
    private val permissions: Permissions,
) {
    private val json = JsonMapper.builder().build()
    private val log = LoggerFactory.getLogger(javaClass)

    /** The sections, each `{id: "org:<id>", label, facts: [{label, value}]}`, in provider id order. */
    fun collect(): List<Map<String, Any?>> {
        if (providers.isEmpty()) return emptyList()
        val caller = AssistantCaller(tenants.current(), permissions)
        var total = 0
        val sections = mutableListOf<Map<String, Any?>>()
        for (provider in providers.sortedBy { it.id }) {
            if (!VALID_ID.matches(provider.id)) {
                log.warn("Assistant context provider with an invalid id skipped")
                continue
            }
            val section = sectionOf(provider, caller) ?: continue
            val size = json.writeValueAsBytes(section).size
            if (total + size > MAX_TOTAL_BYTES) {
                log.info("Assistant organization context full: section {} left out", provider.id)
                continue
            }
            total += size
            sections += section
        }
        return sections
    }

    private fun sectionOf(provider: AssistantContextProvider, caller: AssistantCaller): Map<String, Any?>? {
        val section = try {
            provider.contextFor(caller)
        } catch (error: RuntimeException) {
            // Only the type: the message may carry the plugin's data.
            log.warn("Assistant context provider {} failed ({}): skipped", provider.id, error.javaClass.simpleName)
            return null
        } ?: return null
        val facts = section.facts.take(AssistantContextSection.MAX_FACTS)
            .filter { it.label.isNotBlank() && it.value.isNotBlank() }
            .map { mapOf("label" to it.label.trim().take(MAX_LABEL_CHARS), "value" to it.value.trim().take(MAX_VALUE_CHARS)) }
        if (facts.isEmpty()) return null
        return mapOf(
            "id" to SOURCE_PREFIX + provider.id,
            "label" to provider.label.take(MAX_LABEL_CHARS),
            "facts" to facts,
        )
    }

    companion object {
        /** How the assistant cites a section: `[org:risks]`. */
        const val SOURCE_PREFIX = "org:"
        const val MAX_LABEL_CHARS = 120
        const val MAX_VALUE_CHARS = 300
        /** All sections together: the legislation and the question must keep most of the request. */
        const val MAX_TOTAL_BYTES = 24 * 1024
        private val VALID_ID = Regex("^[a-z][a-z0-9-]{0,39}$")
    }
}

/** The ids and labels of the organization sections a question context carries (`untrusted.organization`). */
internal fun organizationSectionsOf(context: Map<*, *>): Map<String, String> {
    val untrusted = context["untrusted"] as? Map<*, *> ?: return emptyMap()
    val sections = untrusted["organization"] as? List<*> ?: return emptyMap()
    return sections.mapNotNull { raw ->
        val section = raw as? Map<*, *> ?: return@mapNotNull null
        val id = section["id"] as? String ?: return@mapNotNull null
        id to (section["label"] as? String ?: id)
    }.toMap()
}
