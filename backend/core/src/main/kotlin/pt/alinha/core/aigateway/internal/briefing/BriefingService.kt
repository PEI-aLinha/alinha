package pt.alinha.core.aigateway.internal.briefing

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import pt.alinha.core.access.Permissions
import pt.alinha.core.aigateway.AssistantBriefingProvider
import pt.alinha.core.aigateway.AssistantCaller
import pt.alinha.core.aigateway.BriefingAction
import pt.alinha.core.aigateway.BriefingItem
import pt.alinha.core.aigateway.BriefingNextAction
import pt.alinha.core.aigateway.BriefingSection
import pt.alinha.core.aigateway.ClientBriefing
import pt.alinha.core.aigateway.internal.conversation.OrganizationNames
import pt.alinha.core.tenant.TenantContext
import java.time.Clock

/**
 * The consultant's briefing of the current organization (ADR 0024): every [AssistantBriefingProvider]'s section, each
 * from its own plugin with its own permissions, and the next steps those sections propose, ordered by their rules. Only
 * for a caller who holds `conversation:review`: anyone else gets null. A provider that fails or declines is skipped, so
 * the briefing never fails because of one plugin. Text is cut to a fixed size and a route that is not a path relative to
 * the client area is dropped, whatever a plugin sent.
 */
@Service
class BriefingService(
    private val providers: List<AssistantBriefingProvider>,
    private val tenants: TenantContext,
    private val permissions: Permissions,
    private val names: OrganizationNames,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** The briefing of the request's organization, or null when the caller may not review (`conversation:review`). */
    fun current(): ClientBriefing? {
        if (!permissions.has(REVIEW_RESOURCE, REVIEW_ACTION)) return null
        val caller = AssistantCaller(tenants.current(), permissions)
        val sections = providers
            .filter { VALID_ID.matches(it.id) }
            .sortedWith(compareBy({ it.order }, { it.id }))
            .mapNotNull { sectionOf(it, caller) }
        return ClientBriefing(names.current(), clock.instant(), sections.map(::cleaned), nextActionsOf(sections))
    }

    private fun sectionOf(provider: AssistantBriefingProvider, caller: AssistantCaller): BriefingSection? {
        val section = try {
            provider.briefingFor(caller)
        } catch (error: RuntimeException) {
            // Only the type: the message may carry the plugin's data.
            log.warn("Briefing provider {} failed ({}): skipped", provider.id, error.javaClass.simpleName)
            return null
        } ?: return null
        return section.copy(id = provider.id)
    }

    private fun cleaned(section: BriefingSection) = section.copy(
        title = section.title.trim().take(MAX_LABEL_CHARS),
        items = section.items
            .filter { it.label.isNotBlank() && it.value.isNotBlank() }
            .take(MAX_ITEMS)
            .map { BriefingItem(it.label.trim().take(MAX_LABEL_CHARS), it.value.trim().take(MAX_VALUE_CHARS), routeOf(it.route)) },
        nextActions = section.nextActions.take(MAX_ACTIONS_PER_SECTION),
    )

    private fun nextActionsOf(sections: List<BriefingSection>): List<BriefingNextAction> =
        sections.withIndex()
            .flatMap { (index, section) -> section.nextActions.take(MAX_ACTIONS_PER_SECTION).map { index to it } }
            .filter { (_, action) -> action.label.isNotBlank() && action.reason.isNotBlank() }
            .sortedWith(compareBy({ it.second.priority }, { it.first }))
            .take(MAX_ACTIONS)
            .map { (_, action: BriefingAction) ->
                BriefingNextAction(action.label.trim().take(MAX_LABEL_CHARS), action.reason.trim().take(MAX_VALUE_CHARS), routeOf(action.route))
            }

    companion object {
        const val REVIEW_RESOURCE = "conversation"
        const val REVIEW_ACTION = "review"
        const val MAX_ITEMS = 12
        const val MAX_ACTIONS = 6
        const val MAX_ACTIONS_PER_SECTION = 3
        const val MAX_LABEL_CHARS = 120
        const val MAX_VALUE_CHARS = 300
        private val VALID_ID = Regex("^[a-z][a-z0-9-]{0,39}$")

        /** A path relative to the client area, never a URL: `risks`, `assessment/roadmap`. Anything else is dropped. */
        private val ROUTE = Regex("^[A-Za-z0-9_:.-]+(?:/[A-Za-z0-9_:.-]+){0,5}$")

        fun routeOf(route: String?): String? = route?.trim()?.takeIf { ROUTE.matches(it) && it.length <= 200 && ".." !in it }
    }
}
