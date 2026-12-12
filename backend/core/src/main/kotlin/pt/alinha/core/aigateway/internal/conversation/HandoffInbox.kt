package pt.alinha.core.aigateway.internal.conversation

import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import pt.alinha.core.access.Permissions
import pt.alinha.core.aigateway.ActiveHandoff
import pt.alinha.core.aigateway.ActiveHandoffLookup
import pt.alinha.core.aigateway.AssistantCaller
import pt.alinha.core.aigateway.AssistantContextProvider
import pt.alinha.core.aigateway.HandoffReason
import pt.alinha.core.tenant.AssignedTenantReads
import pt.alinha.core.tenant.TenantContext
import java.time.Instant
import java.util.UUID

/** A conversation waiting for the consultant (ADR 0018). Never any text of it, nor the person it belongs to. */
data class HandoffInboxItem(
    val conversationId: UUID,
    val organizationId: UUID,
    val organizationName: String,
    /** `requested`, `low_confidence` or `out_of_scope`. */
    val reason: String,
    val handedOffAt: Instant,
)

/**
 * The consultant's inbox across their clients (ADR 0010, like the notifications' portfolio): every organization of the
 * token's `tenants` claim is read as itself ([AssignedTenantReads]), in its own read-only transaction and with the
 * ordinary tenant filter. Empty for anyone without assigned organizations. The organization's name comes from the
 * organization's own assistant context ([OrganizationNames]): the core holds no names.
 */
@Component
class HandoffInbox(
    private val reads: AssignedTenantReads,
    private val conversations: ConversationRepository,
    private val names: OrganizationNames,
) {
    /** Oldest first, across all the organizations. */
    fun waiting(): List<HandoffInboxItem> =
        reads.readEach {
            val waiting = conversations.findByStatusAndHandoffActiveTrueOrderByHandoffAtAscIdAsc(ConversationStatus.HANDED_OFF)
            if (waiting.isEmpty()) emptyList() else {
                val name = names.current()
                waiting.map { Triple(it, name, it.handoffAt ?: it.updatedAt) }
            }
        }.entries.flatMap { (tenant, rows) ->
            rows.map { (conversation, name, at) ->
                HandoffInboxItem(
                    conversationId = conversation.id,
                    organizationId = tenant.value,
                    organizationName = name,
                    reason = (conversation.handoffReason ?: HandoffReason.REQUESTED).wireName,
                    handedOffAt = at,
                )
            }
        }.sortedWith(compareBy({ it.handedOffAt }, { it.conversationId }))
}

/**
 * The current organization's name, from the `organization` provider of the assistant's context (ADR 0017: fact «Nome»):
 * the name belongs to the organization plugin and the core must not depend on it. A fallback when there is none.
 */
@Component
class OrganizationNames(
    private val providers: List<AssistantContextProvider>,
    private val tenants: TenantContext,
    private val permissions: Permissions,
) {
    fun current(): String {
        val provider = providers.firstOrNull { it.id == PROVIDER } ?: return FALLBACK
        val section = try {
            provider.contextFor(AssistantCaller(tenants.current(), permissions))
        } catch (_: RuntimeException) {
            null
        }
        return section?.facts?.firstOrNull { it.label.equals(NAME_FACT, ignoreCase = true) }?.value?.trim()
            ?.takeIf { it.isNotEmpty() }?.take(MAX_NAME) ?: FALLBACK
    }

    companion object {
        const val PROVIDER = "organization"
        const val NAME_FACT = "Nome"
        const val FALLBACK = "Organização"
        private const val MAX_NAME = 200
    }
}

/** The current organization's active handoff, in a read-only transaction with the ordinary tenant filter. */
@Component
class ConversationActiveHandoffLookup(private val conversations: ConversationRepository) : ActiveHandoffLookup {
    @Transactional(readOnly = true)
    override fun current(): ActiveHandoff? =
        conversations.findFirstByStatusAndHandoffActiveTrueOrderByHandoffAtDescIdDesc(ConversationStatus.HANDED_OFF)?.let {
            ActiveHandoff(it.id, (it.handoffReason ?: HandoffReason.REQUESTED).wireName, it.handoffAt ?: it.updatedAt)
        }
}
