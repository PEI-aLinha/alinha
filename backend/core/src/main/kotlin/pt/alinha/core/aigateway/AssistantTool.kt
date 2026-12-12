package pt.alinha.core.aigateway

/**
 * Data a plugin lets the assistant look up while it answers a chat question (ADR 0023). The model asks for a tool by
 * name, the core runs it with the caller's permissions and sends what it returns back to the model, which may cite it.
 * The core collects every bean of this type; register it in the plugin's `internal` package.
 *
 * Rules for an implementation:
 * - Read-only: never write. It runs on the request thread inside a short read-only transaction (5 s), where the database
 *   refuses a statement that writes and a change to a JPA entity is silently not saved.
 * - Only the current tenant's data (every query filtered by tenant, RNF03): [AssistantCaller.tenant], never anything
 *   in the arguments.
 * - The same permission ([AssistantToolSpec.permission]) and the same release rules as the plugin's own endpoint for
 *   the data (a client sees the risk register and the roadmap only once validated). The core checks the permission;
 *   anything finer is the tool's, and it returns null when the caller may not see the data.
 * - Facts, not judgements: statuses and levels come from the Compliance Engine or stored results (RNF05), never from an
 *   LLM. Nothing AI-generated that a consultant has not approved (RNF12).
 * - No people: no names, emails or phone numbers. The core still redacts the facts (RNF13), but a tool must not rely
 *   on that.
 * - Small: at most [AssistantContextSection.MAX_FACTS] facts. The core cuts what is longer.
 * - Entities: name in [AssistantToolResult.entities] the records the facts are about, when an action of the plugin
 *   changes them ([AssistantParamSpec.entity]). Only records the caller was just shown, with the current tenant's ids.
 *
 * The arguments come from a model and are untrusted: the core passes only the params the spec declares, each already
 * checked against it (type, enum, range, length; only a number written as text is converted) and every required one present. An absent optional
 * param is absent from the map. A STRING arrives as a trimmed, non-empty [String], an INTEGER as an [Int], an ENUM as
 * one of its values. A tool that throws is reported to the model as failed and never fails the answer.
 *
 * It runs on the request thread and only database statements are timed out: a tool reads the database and returns
 * quickly, it never calls another service.
 */
interface AssistantTool {
    val spec: AssistantToolSpec

    /** The facts, or null when there is nothing (or nothing the caller may see). */
    fun call(caller: AssistantCaller, args: Map<String, Any?>): AssistantToolResult?
}

/**
 * [name] is `[a-z][a-z0-9_]*`, at most 64 characters and unique across plugins: the assistant cites its results as
 * `org:<name with hyphens>`. [label] is what the person reads («Ativos»), European Portuguese, at most 120.
 * [description] tells the model when to use it: English, at most 500. [params] (at most 12) are never `personal`:
 * personal data never passes through the model. A spec that breaks a rule is skipped and logged.
 * [progress] is what the person reads while the tool runs («A ver os seus riscos mais altos…»): written here, in
 * European Portuguese, at most 120, never by the model (ADR 0027). Without one the core says «A consultar: <label>».
 */
data class AssistantToolSpec(
    val name: String,
    val label: String,
    val description: String,
    val permission: AssistantPermissionSpec,
    val params: List<AssistantParamSpec> = emptyList(),
    val progress: String? = null,
)

/**
 * What a tool found. No facts means nothing, like null. [entities] are the records behind the facts: an action may only
 * name one of those returned in the same question. The core keeps them for that turn; they are not sent to the model.
 */
data class AssistantToolResult(val facts: List<AssistantFact>, val entities: List<AssistantEntity> = emptyList())

/**
 * A record a tool showed: [type] as an action's param declares it (`asset`), the [id] its endpoint takes, and the [label]
 * the person knows it by (its name), which the card shows.
 */
data class AssistantEntity(val type: String, val id: String, val label: String)
