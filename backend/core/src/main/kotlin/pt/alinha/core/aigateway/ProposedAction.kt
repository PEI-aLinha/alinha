package pt.alinha.core.aigateway

import java.util.UUID

/** Where an operation proposed by the assistant stands. Only `pending` can change, once (ADR 0019). */
enum class ProposedActionState(val wireName: String) {
    PENDING("pending"), EXECUTED("executed"), DISMISSED("dismissed"), FAILED("failed"),
    /** A newer proposal of the same operation replaced it before the person decided: set by the core, never reported. */
    SUPERSEDED("superseded");

    companion object {
        fun of(wireName: String): ProposedActionState? = entries.firstOrNull { it.wireName == wireName }
    }
}

/**
 * Whether the assistant may go on by itself once the person confirms a card (ADR 0023, amendment): [AVAILABLE] is set when
 * the reply that proposed it came from the tool loop, [IN_PROGRESS] while a request is running the model for it (claimed
 * before the AI call, with a lease in [ProposedAction.continuationClaimedAt]; released again if it fails), [DONE] when
 * that continuation has been stored. At most one per card. Older readers see an unknown value as [NONE].
 */
enum class ProposedContinuation(val wireName: String) {
    NONE("none"), AVAILABLE("available"), IN_PROGRESS("in-progress"), DONE("done");

    companion object {
        fun of(wireName: String?): ProposedContinuation = entries.firstOrNull { it.wireName == wireName } ?: NONE
    }
}

/** What the shell calls once the person confirms: [path] has its `{param}` placeholders filled in. */
data class ProposedRequest(val method: String, val path: String, val body: Map<String, Any?>?)

/** One line of the card: the catalogue's own label and value (European Portuguese), never the AI's words. */
data class ProposedDetail(val label: String, val value: String)

/** A param the person types in the card (an e-mail...), with the label to show next to the input. */
data class ProposedPersonalField(val name: String, val label: String)

/** One choice of an enum field: the value sent and the catalogue's label of it. */
data class ProposedOption(val value: String, val label: String)

/**
 * A param of a `write` the person may fill in or correct in the card before confirming. [type] is the catalogue's
 * (`string`, `integer`, `enum`); [value] is what the AI proposed and the core accepted, null when there is none.
 */
data class ProposedField(
    val name: String,
    val label: String,
    val type: String,
    val required: Boolean,
    val value: Any?,
    val options: List<ProposedOption> = emptyList(),
    val minimum: Int? = null,
    val maximum: Int? = null,
    val maxLength: Int? = null,
)

/**
 * An operation the AI proposed and the core validated against the catalogue and the caller's permissions
 * ([AssistantActionProvider]). [summary] is the core's own sentence, never the AI's text. [params] hold the validated
 * values without the personal ones, which the person types in the card ([personalParams]). Nothing runs without the
 * person's click (ADR 0019). [details] and [personalFields] are what the card shows, built by the core from the
 * catalogue's `label` and `valueLabels`: a value without a label is shown as given.
 */
data class ProposedAction(
    val id: UUID,
    val actionId: String,
    val kind: AssistantActionKind,
    val title: String,
    val summary: String,
    val params: Map<String, Any?>,
    val personalParams: List<String>,
    val route: String?,
    val request: ProposedRequest?,
    val state: ProposedActionState = ProposedActionState.PENDING,
    val details: List<ProposedDetail> = emptyList(),
    val personalFields: List<ProposedPersonalField> = emptyList(),
    val fields: List<ProposedField> = emptyList(),
    val continuation: ProposedContinuation = ProposedContinuation.NONE,
    /** When the current [ProposedContinuation.IN_PROGRESS] claim was taken; a claim older than the lease is void. */
    val continuationClaimedAt: java.time.Instant? = null,
    /** The client organization a portfolio proposal is about (ADR 0030); null in an organization's own assistant. */
    val organizationId: UUID? = null,
    /** That client's name, as the core knows it, for the card's title («Águeda: Registar um ativo»). */
    val organizationName: String? = null,
)

/** What an answer is (RF21 as amended, ADR 0019): derived by the services from the sources it cites. */
enum class AnswerKind(val wireName: String) {
    LEGAL("legal"), ORGANIZATION("organization"), GUIDANCE("guidance"), CONVERSATION("conversation");

    companion object {
        fun of(wireName: String?): AnswerKind? = entries.firstOrNull { it.wireName == wireName }
    }
}

/** Why a conversation is, or should be, passed to a consultant (ADR 0018). */
enum class HandoffReason(val wireName: String) {
    REQUESTED("requested"), LOW_CONFIDENCE("low_confidence"), OUT_OF_SCOPE("out_of_scope"), SENSITIVE_TOPIC("sensitive_topic");

    companion object {
        fun of(wireName: String?): HandoffReason? = entries.firstOrNull { it.wireName == wireName }
    }
}

/** The AI Service's signal from deterministic rules (never the model's own confidence): the core decides what follows. */
data class HandoffSignal(val suggested: Boolean, val reason: HandoffReason)
