package pt.alinha.core.aigateway.internal.conversation

import pt.alinha.core.aigateway.AssistantActionKind
import pt.alinha.core.aigateway.ProposedAction
import pt.alinha.core.aigateway.ProposedDetail
import pt.alinha.core.aigateway.ProposedOption
import pt.alinha.core.aigateway.ProposedField
import pt.alinha.core.aigateway.ProposedPersonalField
import pt.alinha.core.aigateway.ProposedActionState
import pt.alinha.core.aigateway.ProposedContinuation
import pt.alinha.core.aigateway.ProposedRequest
import pt.alinha.core.aigateway.internal.changesARecord
import pt.alinha.core.aigateway.internal.subject
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/**
 * Whether this (new) proposal replaces the pending [old] one: the same `write` about the same subject, for the same
 * client in the portfolio assistant (ADR 0030), or [old] names none yet.
 */
internal fun ProposedAction.replaces(old: ProposedAction): Boolean {
    if (kind != AssistantActionKind.WRITE || actionId != old.actionId || organizationId != old.organizationId) return false
    // A change of an existing record: the same record, whatever the values.
    if (changesARecord()) return subject() == old.subject()
    // No required value to compare (an invitation's e-mail is typed in the card): only an exact repeat replaces.
    if (old.fields.none { it.required }) return old.personalParams.isEmpty() && params == old.params
    val theirs = old.subject()
    return theirs == null || theirs == subject()
}

/**
 * `assistant_message.actions`: the validated [ProposedAction]s of a reply, as JSON written and read by hand so the
 * stored form never depends on a mapper's Kotlin or enum handling. Params and body are the validated ones: no
 * personal value is ever stored (they are typed in the card).
 */
internal object StoredActions {
    private val json = JsonMapper.builder().build()

    fun write(actions: List<ProposedAction>): String = json.writeValueAsString(
        actions.map { action ->
            linkedMapOf<String, Any?>(
                "id" to action.id.toString(),
                "actionId" to action.actionId,
                "kind" to action.kind.wireName,
                "title" to action.title,
                "summary" to action.summary,
                "params" to action.params,
                "personalParams" to action.personalParams,
                "route" to action.route,
                "request" to action.request?.let { mapOf("method" to it.method, "path" to it.path, "body" to it.body) },
                "state" to action.state.wireName,
                "continuation" to action.continuation.wireName,
                "continuationClaimedAt" to action.continuationClaimedAt?.toString(),
                "organizationId" to action.organizationId?.toString(),
                "organizationName" to action.organizationName,
                "details" to action.details.map { mapOf("label" to it.label, "value" to it.value) },
                "personalFields" to action.personalFields.map { mapOf("name" to it.name, "label" to it.label) },
                "fields" to action.fields.map { field ->
                    linkedMapOf<String, Any?>(
                        "name" to field.name, "label" to field.label, "type" to field.type, "required" to field.required,
                        "value" to field.value, "options" to field.options.map { mapOf("value" to it.value, "label" to it.label) },
                        "minimum" to field.minimum, "maximum" to field.maximum, "maxLength" to field.maxLength,
                    )
                },
            )
        },
    )

    fun read(text: String): List<ProposedAction> = json.readTree(text).toList().mapNotNull(::actionOf)

    private fun actionOf(node: JsonNode): ProposedAction? {
        val kind = AssistantActionKind.of(node.get("kind").asString()) ?: return null
        val request = node.get("request")?.takeIf { it.isObject }?.let {
            ProposedRequest(it.get("method").asString(), it.get("path").asString(), it.get("body")?.takeIf(JsonNode::isObject)?.let(::objectOf))
        }
        return ProposedAction(
            id = UUID.fromString(node.get("id").asString()),
            actionId = node.get("actionId").asString(),
            kind = kind,
            title = node.get("title").asString(),
            summary = node.get("summary").asString(),
            params = objectOf(node.get("params")),
            personalParams = node.get("personalParams").toList().map { it.asString() },
            route = node.get("route")?.takeIf { it.isString }?.asString(),
            request = request,
            state = ProposedActionState.of(node.get("state").asString()) ?: ProposedActionState.PENDING,
            // Stored before the card showed labels: none, and the card then lists nothing (the summary still says it).
            details = node.get("details").orEmptyList().map { ProposedDetail(it.get("label").asString(), it.get("value").asString()) },
            personalFields = node.get("personalFields").orEmptyList().map { ProposedPersonalField(it.get("name").asString(), it.get("label").asString()) },
            // Stored before the card was a form: no fields, and the card shows its details as before.
            fields = node.get("fields").orEmptyList().map(::fieldOf),
            // Stored before the assistant could continue: it cannot.
            continuation = ProposedContinuation.of(node.get("continuation")?.takeIf { it.isString }?.asString()),
            continuationClaimedAt = node.get("continuationClaimedAt")?.takeIf { it.isString }
                ?.let { runCatching { java.time.Instant.parse(it.asString()) }.getOrNull() },
            organizationId = node.get("organizationId")?.takeIf { it.isString }?.let { runCatching { UUID.fromString(it.asString()) }.getOrNull() },
            organizationName = node.get("organizationName")?.takeIf { it.isString }?.asString(),
        )
    }

    private fun fieldOf(node: JsonNode) = ProposedField(
        name = node.get("name").asString(),
        label = node.get("label").asString(),
        type = node.get("type").asString(),
        required = node.get("required").asBoolean(),
        value = node.get("value")?.let(::plain),
        options = node.get("options").orEmptyList().map { ProposedOption(it.get("value").asString(), it.get("label").asString()) },
        minimum = node.get("minimum")?.takeIf { it.isNumber }?.asInt(),
        maximum = node.get("maximum")?.takeIf { it.isNumber }?.asInt(),
        maxLength = node.get("maxLength")?.takeIf { it.isNumber }?.asInt(),
    )

    private fun JsonNode?.orEmptyList(): List<JsonNode> = this?.takeIf { it.isArray }?.toList().orEmpty()

    private fun objectOf(node: JsonNode): Map<String, Any?> =
        node.properties().associate { (key, value) -> key to plain(value) }

    private fun plain(node: JsonNode): Any? = when {
        node.isString -> node.asString()
        node.isIntegralNumber -> node.asLong().let { if (it in Int.MIN_VALUE..Int.MAX_VALUE) it.toInt() else it }
        node.isNumber -> node.asDouble()
        node.isBoolean -> node.asBoolean()
        node.isObject -> objectOf(node)
        node.isArray -> node.toList().map(::plain)
        else -> null
    }
}
