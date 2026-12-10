package pt.alinha.core.aigateway.internal.conversation

import pt.alinha.core.aigateway.ProposedAction
import java.time.Instant
import java.util.UUID

/** A section of the organization's own data a reply cites (ADR 0017): `org:<id>` and its label («Riscos»). */
data class OrganizationSourceView(val id: String, val label: String)

/** What the shell calls after the person confirms a proposed action, relative to `/api`. */
data class ProposedRequestView(val method: String, val path: String, val body: Map<String, Any?>?)

/** An operation the assistant proposes and the owner confirms (ADR 0019), as the card shows it. */
data class ProposedActionView(
    val id: UUID,
    val actionId: String,
    /** `navigate` or `write`. */
    val kind: String,
    val title: String,
    val summary: String,
    val params: Map<String, Any?>,
    val personalParams: List<String>,
    val route: String?,
    val request: ProposedRequestView?,
    /** `pending`, `executed`, `dismissed` or `failed`. */
    val state: String,
) {
    companion object {
        fun of(action: ProposedAction) = ProposedActionView(
            action.id, action.actionId, action.kind.wireName, action.title, action.summary, action.params,
            action.personalParams, action.route,
            action.request?.let { ProposedRequestView(it.method, it.path, it.body) },
            action.state.wireName,
        )
    }
}

/** A message as the page shows it. `notice` stands for a reply the client may not read yet, or a line of the platform's. */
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
    /** `legal`, `organization`, `guidance` or `conversation` for an answered assistant reply; otherwise null. */
    val answerKind: String?,
    /** The assistant suggests asking the consultant (ADR 0018): the page offers the one-click handoff. */
    val handoffSuggested: Boolean,
    /** Operations the assistant proposes: only to the owner, who is the one that confirms them. */
    val proposedActions: List<ProposedActionView>,
    val createdAt: Instant,
)

/** Why and when a consultant was called; [active] while the assistant is paused. Kept after a hand back. */
data class HandoffView(val reason: String, val at: Instant, val active: Boolean)

data class ConversationView(
    val id: UUID,
    /** `question` or `policy_draft`. */
    val kind: String,
    val topic: String?,
    /** `open`, `awaiting_review`, `reviewed` or `handed_off`. */
    val status: String,
    /** Set once a consultant was called (ADR 0018). */
    val handoff: HandoffView?,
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
        handoff = conversation.handoffReason?.let { reason ->
            conversation.handoffAt?.let { HandoffView(reason.wireName, it, conversation.handoffActive) }
        },
        mine = conversation.ownerSub == caller,
        createdAt = conversation.createdAt,
        updatedAt = conversation.updatedAt,
        // Its owner never reads a held reply, even with `conversation:review`: someone else must approve it.
        messages = messages.map { of(labels, it, reviewer && conversation.ownerSub != caller, conversation.ownerSub == caller) },
    )

    /** A held reply never reaches the client: not its text, not its sources (RNF12). */
    private fun of(labels: OrganizationSourceLabels, message: Message, seesHeld: Boolean, owner: Boolean): MessageView =
        if (message.heldForReview && !seesHeld) {
            MessageView(
                message.id, "notice", HELD_NOTICE, emptyList(), emptyList(), false, false, true, false,
                null, false, emptyList(), message.createdAt,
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
                answerKind = message.answerKind,
                handoffSuggested = message.handoffSuggested && owner,
                proposedActions = if (owner) message.actions.map(ProposedActionView::of) else emptyList(),
                createdAt = message.createdAt,
            )
        }
}
