package pt.alinha.core.aigateway

/**
 * An operation the assistant may PROPOSE (ADR 0019): the model never executes anything. The core validates every
 * proposal against these specs and the caller's permissions, and the person confirms it in a card; the shell then
 * calls [AssistantActionSpec.request] with the person's own session, so the plugin's endpoint applies its own
 * `@RequiresPermission`, tenant filter and audit as for any click in the UI.
 *
 * The core's catalogue (`contracts/assistant/actions.v2.yaml`) covers the MVP plugins. A plugin that needs context ids
 * (an assessment id, say) or has operations of its own contributes a bean of this type instead; no core code changes.
 *
 * Rules for an implementation:
 * - Propose only what the plugin's own endpoint already allows, and set [AssistantActionSpec.permission] to the one that
 *   endpoint requires: the core filters with it and the endpoint checks it again.
 * - Never an operation that validates, approves or publishes for a consultant (RNF12), connects an external system or
 *   authorises a domain (ADR 0009): those stay human steps on the plugin's page.
 * - An operation on an existing record declares its id param with [AssistantParamSpec.entity]: the model never decides
 *   which record. It is offered only when the assistant's tools run (ADR 0023), and a proposal stands only if it names a
 *   record a tool returned in that question. A `PATCH` changes just what its body carries: send only descriptive
 *   attributes, never a status, level or approval, and keep what is absent.
 * - `{name}` in [AssistantActionSpec.request]'s path is filled from the param of that name (URL-encoded, never
 *   personal); the other params form the request body.
 * - Ids are `[a-z][a-z0-9-]*`, at most 64 characters, unique across the core's catalogue and every provider. A spec
 *   that breaks a rule is skipped and logged; one that throws never fails the answer.
 */
interface AssistantActionProvider {
    fun actions(): List<AssistantActionSpec>
}

/** What a proposed action does for the person: opens a page, or calls an endpoint after the person confirms. */
enum class AssistantActionKind(val wireName: String) {
    NAVIGATE("navigate"), WRITE("write");

    companion object {
        fun of(wireName: String): AssistantActionKind? = entries.firstOrNull { it.wireName == wireName }
    }
}

enum class AssistantParamType(val wireName: String) {
    STRING("string"), INTEGER("integer"), ENUM("enum");

    companion object {
        fun of(wireName: String): AssistantParamType? = entries.firstOrNull { it.wireName == wireName }
    }
}

/**
 * One parameter. [personal] ones (e-mail, NIF, phone) never go to or come from the AI: the person types them in the
 * card (RNF13). [values] is for an enum; [minimum] and [maximum] for an integer; [maxLength] for a string.
 */
data class AssistantParamSpec(
    val name: String,
    val type: AssistantParamType,
    val required: Boolean = false,
    val personal: Boolean = false,
    val description: String = "",
    val values: List<String> = emptyList(),
    val minimum: Int? = null,
    val maximum: Int? = null,
    val maxLength: Int? = null,
    /** European Portuguese: what the card shows next to the value (and next to the input of a personal one). Defaults to [name]. */
    val label: String? = null,
    /** European Portuguese: what the card shows for each of an enum's [values]; one without a label is shown as given. */
    val valueLabels: Map<String, String> = emptyMap(),
    /**
     * The [AssistantEntity.type] this param refers to (a `string`, never `personal`): its value is the id, or the unique
     * exact label, of an entity an [AssistantTool] returned in this question, and the card shows that label.
     */
    val entity: String? = null,
)

/** A permission as `@RequiresPermission(resource, action)`. */
data class AssistantPermissionSpec(val resource: String, val action: String)

/** What the shell calls after the click, relative to `/api`. */
data class AssistantRequestSpec(val method: String, val path: String)

/**
 * [permission] gates a `write` (no permission means nobody may use it). A `navigate` action is gated page by page with
 * [pagePermissions] (the value of its enum param -> the page's own permission), or by [permission] for all of them.
 * [summary], when set, is the core's Portuguese sentence for the card with `{param}` placeholders; without it the core
 * builds a generic one from [label] and the params. The AI never writes it.
 */
data class AssistantActionSpec(
    val id: String,
    val kind: AssistantActionKind,
    /** European Portuguese: the card's title. */
    val label: String,
    /** English, for the model: when to propose it. */
    val description: String,
    val permission: AssistantPermissionSpec? = null,
    val request: AssistantRequestSpec? = null,
    val params: List<AssistantParamSpec> = emptyList(),
    val pagePermissions: Map<String, AssistantPermissionSpec> = emptyMap(),
    val summary: String? = null,
    /**
     * Set on a `POST` that creates a record the assistant may go on with (ADR 0023, amendment): once the person confirms,
     * the shell reports the `id` of the record the endpoint returned, and the next turn may point at it. Never set by the AI.
     */
    val produces: AssistantProducedRecord? = null,
)

/**
 * The record an operation creates: its [entity] type as an action's param declares it ([AssistantParamSpec.entity]), and
 * [labelParam], the param of the operation that is its name (what the person knows it by).
 */
data class AssistantProducedRecord(val entity: String, val labelParam: String)
