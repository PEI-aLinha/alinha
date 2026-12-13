package pt.alinha.core.aigateway.internal.conversation

import pt.alinha.core.aigateway.ProposedAction
import pt.alinha.core.aigateway.ProposedContinuation
import java.time.Instant
import java.util.UUID

/** A section of the organization's own data a reply cites (ADR 0017): `org:<id>` and its label («Riscos»). */
data class OrganizationSourceView(val id: String, val label: String)

/** What the shell calls after the person confirms a proposed action, relative to `/api`. */
data class ProposedRequestView(val method: String, val path: String, val body: Map<String, Any?>?)

/** One line of the card (`Criticidade` / `Alta`). */
data class ProposedDetailView(val label: String, val value: String)

/** A param the person types in the card, with the label to show next to the input. */
data class PersonalFieldView(val name: String, val label: String)

data class ProposedOptionView(val value: String, val label: String)

/** One input of the card's form. */
data class ProposedFieldView(
    val name: String,
    val label: String,
    /** `string`, `integer` or `enum`. */
    val type: String,
    val required: Boolean,
    val value: Any?,
    val options: List<ProposedOptionView>,
    val minimum: Int?,
    val maximum: Int?,
    val maxLength: Int?,
)

/** Where what an executed operation created or changed is shown, as a route of the organization. */
private val RESULT_ROUTES = mapOf(
    "create-asset" to "assets", "create-service" to "assets", "create-risk" to "risks",
    "start-assessment" to "assessment", "submit-assessment" to "assessment/results",
    "invite-analyst" to "team", "mark-notifications-read" to "notifications",
    "update-asset" to "assets", "update-service" to "assets",
    "save-answer" to "assessment", "save-assigned-answer" to "tasks", "delegate-question" to "assessment",
    "undelegate-question" to "assessment", "create-roadmap-action" to "roadmap", "assign-roadmap-action" to "roadmap",
    "update-roadmap-progress" to "roadmap", "remind-roadmap-action" to "roadmap",
    "update-risk" to "risks", "mark-risk-treated" to "risks", "archive-risk" to "risks", "reopen-risk" to "risks",
    "draft-risk-scenario" to "risks", "delete-asset" to "assets", "delete-service" to "assets",
    "update-organization-profile" to "organization", "answer-scope-question" to "organization/scope",
    "set-task-due-date" to "tasks", "cancel-task" to "tasks", "remove-member" to "team", "revoke-invitation" to "team",
    "mark-notification-read" to "notifications",
)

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
    /** What the card lists, one line per param, from the catalogue's labels (never the AI's words). */
    val details: List<ProposedDetailView>,
    val personalFields: List<PersonalFieldView>,
    val route: String?,
    val request: ProposedRequestView?,
    /** `pending`, `executed`, `dismissed`, `failed` or `superseded`. */
    val state: String,
    /** The card's form; empty for a `navigate` and for a card stored before it was a form. */
    val fields: List<ProposedFieldView>,
    /** Derived, never stored: older cards get it too. */
    val resultRoute: String?,
    /** The assistant may go on by itself once this card is confirmed (`POST .../continue`): at most once. */
    val canContinue: Boolean,
    /** The client the card is about, in the portfolio assistant (ADR 0030); null in an organization's own assistant. */
    val organizationId: UUID? = null,
    val organizationName: String? = null,
) {
    companion object {
        fun of(action: ProposedAction) = ProposedActionView(
            action.id, action.actionId, action.kind.wireName, action.title, action.summary, action.params,
            action.personalParams,
            action.details.map { ProposedDetailView(it.label, it.value) },
            action.personalFields.map { PersonalFieldView(it.name, it.label) },
            action.route,
            action.request?.let { ProposedRequestView(it.method, it.path, it.body) },
            action.state.wireName,
            action.fields.map { field ->
                ProposedFieldView(
                    field.name, field.label, field.type, field.required, field.value,
                    field.options.map { ProposedOptionView(it.value, it.label) }, field.minimum, field.maximum, field.maxLength,
                )
            },
            RESULT_ROUTES[action.actionId],
            action.continuation == ProposedContinuation.AVAILABLE,
            action.organizationId, action.organizationName,
        )
    }
}

/** The owner's rating of a reply: `up` or `down`, and why when it was a `down`. */
data class FeedbackView(val rating: String, val reason: String?)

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
    /** The owner's rating of this reply; null when not rated, and for anyone but the owner. */
    val feedback: FeedbackView? = null,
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

/** Counts of ratings in the organization: no text, no person. [reasons] has every reason (and `none`), 0 when unused. */
data class AssistantFeedbackSummary(val up: Int, val down: Int, val reasons: Map<String, Int>)

data class ConversationList(val conversations: List<ConversationView>)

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

    /** [message] as its owner reads it (a held reply is not one the owner can rate, so it is never asked for here). */
    fun ownerMessage(labels: OrganizationSourceLabels, message: Message): MessageView = of(labels, message, seesHeld = false, owner = true)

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
                feedback = if (owner) message.feedbackRating?.let { FeedbackView(it, message.feedbackReason) } else null,
            )
        }
}
