package pt.alinha.core.aigateway.internal.conversation

import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import pt.alinha.core.aigateway.AssistantBriefingProvider
import pt.alinha.core.aigateway.AssistantCaller
import pt.alinha.core.aigateway.BriefingAction
import pt.alinha.core.aigateway.BriefingItem
import pt.alinha.core.aigateway.BriefingSection
import pt.alinha.core.aigateway.BriefingStatus
import pt.alinha.core.aigateway.HandoffReason
import pt.alinha.core.tenant.TenantContext
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * The conversations of the organization that wait for the consultant (ADR 0024): replies held for review and
 * conversations handed off (ADR 0016, 0018). Counts, the age of the oldest in days and the reasons: never the text of a
 * message, the topic, nor who the conversation belongs to. Only for who may review them (`conversation:review`).
 */
@Component
class ConversationBriefingProvider(
    private val conversations: ConversationRepository,
    private val tenants: TenantContext,
    private val clock: Clock = Clock.systemUTC(),
) : AssistantBriefingProvider {
    override val id = ID
    override val order = ORDER

    @Transactional(readOnly = true)
    override fun briefingFor(caller: AssistantCaller): BriefingSection? {
        if (!caller.can("conversation", "review")) return null
        if (runCatching { tenants.current() }.getOrNull() != caller.tenant) return null
        val waiting = waitingConversations()
        if (waiting.isEmpty()) {
            return BriefingSection(ID, TITLE, BriefingStatus.OK, listOf(BriefingItem("À espera de um consultor", "nenhuma conversa")))
        }
        val oldestDays = Duration.between(waiting.minOf { it.since }, clock.instant()).toDays().coerceAtLeast(0)
        val reasons = waiting.groupingBy { it.reason }.eachCount().entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .joinToString("; ") { "${it.key}: ${it.value}" }
        val count = if (waiting.size == 1) "1 conversa" else "${waiting.size} conversas"
        return BriefingSection(
            id = ID,
            title = TITLE,
            status = BriefingStatus.ATTENTION,
            items = listOf(
                BriefingItem("À espera de um consultor", count),
                BriefingItem("A mais antiga espera há", if (oldestDays == 1L) "1 dia" else "$oldestDays dias"),
                BriefingItem("Motivos", reasons),
            ),
            nextActions = listOf(
                BriefingAction(
                    label = "Rever as conversas à espera",
                    reason = "$count à espera de um consultor; a mais antiga há $oldestDays dia(s).",
                    priority = PRIORITY,
                ),
            ),
        )
    }

    private data class Waiting(val reason: String, val since: Instant)

    private fun waitingConversations(): List<Waiting> {
        val review = conversations.findByStatus(ConversationStatus.AWAITING_REVIEW)
            .map { Waiting(REVIEW_REASON, it.lastActivityAt) }
        val handedOff = conversations.findByStatusAndHandoffActiveTrueOrderByHandoffAtAscIdAsc(ConversationStatus.HANDED_OFF)
            .map { Waiting(REASONS.getValue(it.handoffReason ?: HandoffReason.REQUESTED), it.handoffAt ?: it.updatedAt) }
        return review + handedOff
    }

    companion object {
        const val ID = "conversations"
        const val ORDER = 60
        const val PRIORITY = 20
        private const val TITLE = "Conversas à espera"
        private const val REVIEW_REASON = "resposta a rever"
        private val REASONS = mapOf(
            HandoffReason.REQUESTED to "pedido pelo cliente",
            HandoffReason.LOW_CONFIDENCE to "o assistente não tinha confiança",
            HandoffReason.OUT_OF_SCOPE to "fora do âmbito do assistente",
            HandoffReason.SENSITIVE_TOPIC to "tema sensível",
        )
    }
}
