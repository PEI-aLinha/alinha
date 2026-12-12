package pt.alinha.core.aigateway.internal.briefing

import org.springframework.stereotype.Component
import pt.alinha.core.aigateway.AssistantCaller
import pt.alinha.core.aigateway.AssistantParamSpec
import pt.alinha.core.aigateway.AssistantParamType
import pt.alinha.core.aigateway.AssistantPermissionSpec
import pt.alinha.core.aigateway.AssistantTool
import pt.alinha.core.aigateway.AssistantToolResult
import pt.alinha.core.aigateway.AssistantToolSpec
import pt.alinha.core.tenant.TenantContext

/**
 * The consultant's briefing of the organization on demand (ADR 0024), the same content as `GET /api/assistant/briefing`:
 * without arguments one fact per section and the next steps, with `section` that section's items. Offered only to who
 * holds `conversation:review`. Never a person's data, message text or an actor's name: those are not in the briefing.
 */
@Component
class GetClientBriefingTool(
    private val briefing: BriefingService,
    private val tenants: TenantContext,
) : AssistantTool {
    override val spec = AssistantToolSpec(
        name = "get_client_briefing",
        label = "Ficha do cliente",
        progress = "A abrir a ficha do cliente…",
        description = "The consultant's briefing of this client organization: per area (organization and NIS2 scope, " +
            "assessment and roadmap, assets and risks, code repository, external surface, conversations waiting for a " +
            "consultant, changes in the last 7 days) its state and key counts, plus the suggested next steps. Give " +
            "section (an area id from the summary) to get that area's items. Use it before advising the consultant.",
        permission = AssistantPermissionSpec(BriefingService.REVIEW_RESOURCE, BriefingService.REVIEW_ACTION),
        params = listOf(
            AssistantParamSpec(
                "section", AssistantParamType.STRING, maxLength = SECTION_MAX,
                description = "An area id (organization, assessment, risk-assets, code-repository, external-surface, " +
                    "conversations, changes); the summary of every area when absent.",
            ),
        ),
    )

    override fun call(caller: AssistantCaller, args: Map<String, Any?>): AssistantToolResult? {
        if (!caller.can(BriefingService.REVIEW_RESOURCE, BriefingService.REVIEW_ACTION)) return null
        if (runCatching { tenants.current() }.getOrNull() != caller.tenant) return null
        val current = briefing.current() ?: return null
        val wanted = args["section"] as String?
        val facts = if (wanted == null) {
            BriefingFacts.summary(current)
        } else {
            current.sections.firstOrNull { it.id == wanted }?.let(BriefingFacts::detail).orEmpty()
        }
        return facts.takeIf { it.isNotEmpty() }?.let { AssistantToolResult(it) }
    }

    private companion object {
        const val SECTION_MAX = 40
    }
}
