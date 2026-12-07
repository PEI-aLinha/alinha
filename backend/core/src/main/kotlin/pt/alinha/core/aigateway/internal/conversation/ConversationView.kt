package pt.alinha.core.aigateway.internal.conversation

import java.time.Instant
import java.util.UUID

/** A section of the organization's own data a reply cites (ADR 0017): `org:<id>` and its label («Riscos»). */
data class OrganizationSourceView(val id: String, val label: String)

/** A message as the page shows it. `notice` stands for a reply the client may not read yet. */
data class MessageView(
    val id: UUID,
    /** `user`, `assistant`, `consultant` or `notice`. */
    val role: String,
    val text: String,
    /** The legislation references the reply cites. */
    val sources: List<String>,
    /** The sections of the organization's own data the reply cites (ADR 0017). */
    val organizationSources: List<OrganizationSourceView>,
    val aiGenerated: Boolean,
    val notAnswered: Boolean,
    val heldForReview: Boolean,
    val edited: Boolean,
    val createdAt: Instant,
)

data class ConversationView(
    val id: UUID,
    /** `question` or `policy_draft`. */
    val kind: String,
    val topic: String?,
    /** `open`, `awaiting_review` or `reviewed`. */
    val status: String,
    val mine: Boolean,
    val createdAt: Instant,
    val updatedAt: Instant,
    val messages: List<MessageView>,
)

data class ConversationList(val consultantEmail: String?, val conversations: List<ConversationView>)

internal object Views {
    const val HELD_NOTICE = "A aguardar que a equipa de consultoria verifique e aprove."

    fun of(
        labels: OrganizationSourceLabels,
        conversation: Conversation,
        messages: List<Message>,
        caller: String,
        reviewer: Boolean,
    ) = ConversationView(
        id = conversation.id,
        kind = conversation.kind.value,
        topic = conversation.topic,
        status = conversation.status.value,
        mine = conversation.ownerSub == caller,
        createdAt = conversation.createdAt,
        updatedAt = conversation.updatedAt,
        // Its owner never reads a held reply, even with `conversation:review`: someone else must approve it.
        messages = messages.map { of(labels, it, reviewer && conversation.ownerSub != caller) },
    )

    /** A held reply never reaches the client: not its text, not its sources (RNF12). */
    private fun of(labels: OrganizationSourceLabels, message: Message, seesHeld: Boolean): MessageView =
        if (message.heldForReview && !seesHeld) {
            MessageView(
                message.id, "notice", HELD_NOTICE, emptyList(), emptyList(), false, false, true, false, message.createdAt,
            )
        } else {
            val (organization, legislation) = message.sources.partition { it.startsWith(OrganizationSourceLabels.PREFIX) }
            MessageView(
                id = message.id,
                role = message.role.value,
                text = message.text,
                sources = legislation,
                organizationSources = organization.map { OrganizationSourceView(it, labels.labelOf(it)) },
                aiGenerated = message.role == MessageRole.ASSISTANT,
                notAnswered = message.notAnswered,
                heldForReview = message.heldForReview,
                edited = message.originalText != null,
                createdAt = message.createdAt,
            )
        }
}
