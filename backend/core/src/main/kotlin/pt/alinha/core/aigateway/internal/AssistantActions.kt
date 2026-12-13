package pt.alinha.core.aigateway.internal

import org.slf4j.LoggerFactory
import org.springframework.core.io.ClassPathResource
import org.springframework.stereotype.Component
import pt.alinha.core.access.Permissions
import pt.alinha.core.aigateway.AssistantActionKind
import pt.alinha.core.aigateway.AssistantActionProvider
import pt.alinha.core.aigateway.AssistantActionSpec
import pt.alinha.core.aigateway.AssistantEntity
import pt.alinha.core.aigateway.AssistantParamSpec
import pt.alinha.core.aigateway.AssistantParamType
import pt.alinha.core.aigateway.AssistantPermissionSpec
import pt.alinha.core.aigateway.AssistantProducedRecord
import pt.alinha.core.aigateway.AssistantRequestSpec
import pt.alinha.core.aigateway.ProposedAction
import pt.alinha.core.aigateway.ProposedDetail
import pt.alinha.core.aigateway.ProposedOption
import pt.alinha.core.aigateway.ProposedField
import pt.alinha.core.aigateway.ProposedPersonalField
import pt.alinha.core.aigateway.ProposedRequest
import tools.jackson.databind.JsonNode
import tools.jackson.dataformat.yaml.YAMLMapper
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * What a `write` is about, or null when it names nothing yet: the record a `PATCH` changes (its path), otherwise the
 * first required value (the name, the threat).
 */
internal fun ProposedAction.subject(): String? =
    if (changesARecord()) request?.path else fields.firstOrNull { it.required }?.value?.toString()?.trim()?.lowercase()

/** A partial change of one existing record. */
internal fun ProposedAction.changesARecord(): Boolean = request?.method == "PATCH"

/** What the core made of a proposal: the card, or the reason it was refused, written for the model and never echoing a value. */
internal sealed interface ProposalCheck {
    data class Accepted(val action: ProposedAction) : ProposalCheck
    data class Rejected(val reason: String, val denied: Boolean = false) : ProposalCheck
}

/** The `propose_<id>` tool of one operation: [definition] is what `POST /v1/agent/turns` offers. */
internal data class ProposalTool(val name: String, val actionId: String, val label: String, val definition: Map<String, Any?>)

/**
 * The operations the assistant may propose (ADR 0019): the catalogue `contracts/assistant/actions.v4.yaml` (shipped in
 * the jar) plus every [AssistantActionProvider] bean. It does three things, and never trusts the AI Service:
 *
 * 1. [contextActions]: the specs the caller may use, as `context.assistant.actions` of the AI contract.
 * 2. [validate]: what the AI proposed, checked again: a known and offered id, a permitted caller, params that fit the
 *    spec (unknown ones dropped, `personal` ones removed), at most [MAX_PROPOSALS]; an invalid proposal is dropped. A
 *    param that names a record must match an entity a tool returned in this question (ADR 0023).
 * 3. The [ProposedAction] the person confirms: a fresh id, the core's Portuguese summary, the page or the request.
 *
 * Nothing is executed here, and nothing logged but counts: params are what the person asked for.
 */
@Component
class AssistantActions(
    private val providers: List<AssistantActionProvider>,
    private val permissions: Permissions,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val specs: List<AssistantActionSpec> by lazy { merge() }

    /** Every valid spec, whoever may use it. */
    fun all(): List<AssistantActionSpec> = specs

    /** The specs the caller of the current request may confirm: `navigate` keeps only the pages they may open. */
    fun allowed(): List<AssistantActionSpec> = specs.mapNotNull(::allowedVersion)

    /**
     * `context.assistant.actions`: the allowed specs shaped as the AI contract wants them. [withReferences] is true only
     * for the tool loop: without tools no record can be looked up, so an operation on one is not offered at all.
     */
    fun contextActions(withReferences: Boolean = false): List<Map<String, Any?>> = contextActionsOf(allowed(), withReferences)

    /**
     * The operations the portfolio assistant may propose for a client (ADR 0030), whatever the consultant may do in any
     * one of them: that is checked per client when a proposal is made. Every operation but those about the signed-in
     * person themselves ([PORTFOLIO_EXCLUDED]).
     */
    fun portfolioSpecs(): List<AssistantActionSpec> = specs.filter { it.id !in PORTFOLIO_EXCLUDED }

    /** [portfolioSpecs] as `context.assistant.actions` of the portfolio's turn (the tool loop: records can be looked up). */
    fun portfolioContextActions(): List<Map<String, Any?>> = contextActionsOf(portfolioSpecs(), withReferences = true)

    private fun contextActionsOf(specs: List<AssistantActionSpec>, withReferences: Boolean): List<Map<String, Any?>> = specs
        .filter { spec -> withReferences || spec.params.none { it.entity != null } }
        .take(MAX_CONTEXT_ACTIONS)
        .map { spec ->
            mapOf(
                "id" to spec.id,
                "label" to spec.label,
                "description" to spec.description,
                "params" to spec.params.map { paramOf(it, spec) },
            )
        }

    /**
     * Validates [raw] (`AiDraft.proposedActions`, already checked against the contract's shape) for the current caller.
     * [offered] are the ids that went out in `context.assistant.actions`: a proposal for another one is dropped, as is
     * everything when null (the request offered no actions). [entities] are the records the tools returned in this
     * question.
     */
    fun validate(raw: Any?, offered: Collection<String>?, entities: List<AssistantEntity> = emptyList()): List<ProposedAction> {
        val proposals = raw as? List<*> ?: return emptyList()
        if (proposals.isEmpty() || offered == null) return emptyList()
        val allowed = allowed().associateBy { it.id }
        val kept = LinkedHashMap<Pair<String, Any>, ProposedAction>()
        var dropped = 0
        for (proposal in proposals) {
            val built = ((proposal as? Map<*, *>)?.let { build(it, allowed, offered.toSet(), entities) } as? ProposalCheck.Accepted)?.action
            if (built == null) {
                dropped++
                continue
            }
            // The same operation twice, or twice about the same thing, is one card: confirming both would write twice.
            kept.putIfAbsent(built.actionId to (built.subject() ?: built.params), built)
        }
        if (dropped > 0) log.info("Assistant proposals dropped by validation: {}", dropped)
        return kept.values.take(MAX_PROPOSALS)
    }

    /**
     * The proposal the model made by calling `propose_<id>` (ADR 0023, amendment): the same checks as [validate], but a
     * value the model gave that does not fit is reported, with the param and what it accepts and never the value, so it
     * can correct the call. A value it left out is still the person's to fill in the card, as in [validate].
     */
    internal fun propose(actionId: String, arguments: Map<*, *>, entities: List<AssistantEntity>): ProposalCheck {
        val spec = allowed().firstOrNull { it.id == actionId } ?: return ProposalCheck.Rejected(UNAVAILABLE, denied = true)
        val given = spec.params.filter { !it.personal }.mapNotNull { param ->
            AssistantParams.written(param, arguments[param.name])?.let { param.name to it }
        }.toMap()
        return build(mapOf("actionId" to actionId, "params" to given), mapOf(actionId to spec), setOf(actionId), entities, strict = true)
    }

    /** One `propose_<id>` tool per operation the caller may confirm (ADR 0023, amendment), in the catalogue's order. */
    internal fun proposalTools(): List<ProposalTool> = proposalToolsOf(allowed())

    /** One `propose_<id>` tool per [portfolioSpecs] operation: the portfolio assistant adds the client (`organization_id`). */
    internal fun portfolioProposalTools(): List<ProposalTool> = proposalToolsOf(portfolioSpecs())

    private fun proposalToolsOf(specs: List<AssistantActionSpec>): List<ProposalTool> = specs.mapNotNull { spec ->
        val name = PROPOSAL_PREFIX + spec.id.replace('-', '_')
        if (name.length > MAX_TOOL_NAME) {
            log.warn("Assistant action {} has no propose tool: its name is longer than {}", spec.id, MAX_TOOL_NAME)
            return@mapNotNull null
        }
        val params = spec.params.filter { !it.personal }
        ProposalTool(
            name, spec.id, spec.label,
            mapOf(
                "name" to name,
                "description" to PROPOSAL_INTRO + spec.description,
                "parameters" to mapOf(
                    "type" to "object",
                    "properties" to params.associate { it.name to proposalSchema(it, spec) },
                    // What the card cannot ask for (a record, a page) is required; the rest may be left to the person.
                    "required" to params.filter { it.required && !fillable(it, spec) }.map { it.name },
                    "additionalProperties" to false,
                ),
            ),
        )
    }

    private fun proposalSchema(param: AssistantParamSpec, spec: AssistantActionSpec): Map<String, Any?> {
        val schema = AssistantParams.schema(param, enumValues(param, spec))
        if (!fillable(param, spec)) return schema
        val note = if (isPersonName(param)) PERSON_NOTE else FILL_NOTE
        return schema + ("description" to listOf(param.description, note).filter { it.isNotBlank() }.joinToString(" "))
    }

    private fun build(
        proposal: Map<*, *>,
        allowed: Map<String, AssistantActionSpec>,
        offered: Set<String>,
        entities: List<AssistantEntity>,
        strict: Boolean = false,
    ): ProposalCheck {
        val id = proposal["actionId"] as? String ?: return ProposalCheck.Rejected(UNAVAILABLE, denied = true)
        if (id !in offered) return ProposalCheck.Rejected(UNAVAILABLE, denied = true)
        val spec = allowed[id] ?: return ProposalCheck.Rejected(UNAVAILABLE, denied = true)
        val given = proposal["params"] as? Map<*, *> ?: emptyMap<Any?, Any?>()
        val params = LinkedHashMap<String, Any?>()
        val labels = HashMap<String, String>()
        val problems = mutableListOf<String>()
        for (param in spec.params) {
            if (param.personal) continue // the AI never fills them in, whatever it sent
            val value = given[param.name]
            if (param.entity != null) {
                if (value == null && !param.required) continue
                // Which record is never the model's to decide: one the person was not shown drops the proposal.
                val record = referenced(param.entity, value, entities)
                if (record == null) {
                    problems += "param '${param.name}' must be the id, or the exact name, of a ${param.entity} that a tool " +
                        "returned in this conversation turn: look it up with a tool first, then propose again"
                    continue
                }
                params[param.name] = record.id
                labels[param.name] = record.label
                continue
            }
            val valid = if (value == null) null else check(param, value, spec)
            when {
                valid != null -> params[param.name] = valid
                // The person types it in the card; only what the card cannot ask for (an id, a page) drops the proposal.
                param.required && !fillable(param, spec) ->
                    problems += "param '${param.name}' is required and must be ${AssistantParams.expected(param, enumValues(param, spec))}"
                strict && value != null ->
                    problems += "param '${param.name}' is not valid: expected ${AssistantParams.expected(param, enumValues(param, spec))}"
            }
        }
        if (problems.isNotEmpty()) return ProposalCheck.Rejected(problems.joinToString("; "))
        val personal = spec.params.filter { it.personal }.map { it.name }
        val details = detailsOf(spec, params, labels)
        val personalFields = spec.params.filter { it.personal }.map { ProposedPersonalField(it.name, it.label ?: it.name) }
        val fields = fieldsOf(spec, params)
        return when (spec.kind) {
            AssistantActionKind.NAVIGATE -> {
                val page = params["page"] as? String ?: return ProposalCheck.Rejected("param 'page' is required")
                ProposalCheck.Accepted(
                    ProposedAction(
                        UUID.randomUUID(), spec.id, spec.kind, spec.label, summaryOf(spec, params, labels), params, personal,
                        route = page, request = null, details = details, personalFields = personalFields,
                    ),
                )
            }
            AssistantActionKind.WRITE -> {
                val request = spec.request ?: return ProposalCheck.Rejected(UNAVAILABLE, denied = true)
                val placeholders = PLACEHOLDER.findAll(request.path).map { it.groupValues[1] }.toSet()
                // Encoding leaves dots alone, and a "." or ".." segment would reach another endpoint with the person's session.
                if (placeholders.any { params[it].toString() in DOT_SEGMENTS }) return ProposalCheck.Rejected("a param is not valid")
                val path = PLACEHOLDER.replace(request.path) { match ->
                    URLEncoder.encode(params[match.groupValues[1]].toString(), StandardCharsets.UTF_8).replace("+", "%20")
                }
                val bodyParams = spec.params.filter { it.name !in placeholders }
                val body = if (bodyParams.isEmpty() || request.method == "DELETE") null
                else params.filterKeys { it !in placeholders }
                // A change that changes nothing is no operation.
                if (request.method == "PATCH" && params.keys.none { it !in placeholders && it !in labels }) {
                    val names = spec.params.filter { fillable(it, spec) }.joinToString(", ") { it.name }
                    return ProposalCheck.Rejected("nothing to change: give at least one of: $names")
                }
                ProposalCheck.Accepted(
                    ProposedAction(
                        UUID.randomUUID(), spec.id, spec.kind, spec.label, summaryOf(spec, params, labels), params, personal,
                        route = null, request = ProposedRequest(request.method, path, body),
                        details = details, personalFields = personalFields, fields = fields,
                    ),
                )
            }
        }
    }

    /**
     * The card after the person confirmed it with their own [values]: the same operation, its params, details and
     * sentence rebuilt from the values that fit the spec. Anything else is ignored: the write already happened.
     */
    fun amend(action: ProposedAction, values: Map<String, Any?>): ProposedAction {
        val spec = specs.firstOrNull { it.id == action.actionId } ?: return action
        val editable = spec.params.filter { fillable(it, spec) }
        if (editable.isEmpty() || action.fields.isEmpty()) return action
        val params = LinkedHashMap(action.params)
        for (param in editable) {
            if (param.name !in values) {
                // A partial change sends only what the card holds, so what is not reported was not changed.
                if (action.changesARecord()) params.remove(param.name)
                continue
            }
            val valid = values[param.name]?.let { check(param, it, spec) }
            if (valid == null) params.remove(param.name) else params[param.name] = valid
        }
        // A required value the report leaves out or garbles keeps what the card had: the report is only a record.
        if (editable.any { it.required && params[it.name] == null }) {
            log.warn("assistant action {} reported without a valid required value; card left as proposed", action.actionId)
            return action
        }
        // The record's name is only kept in the card's own lines.
        val labels = spec.params.filter { it.entity != null }.mapNotNull { param ->
            action.details.firstOrNull { it.label == (param.label ?: param.name) }?.let { param.name to it.value }
        }.toMap()
        return action.copy(
            params = params, summary = summaryOf(spec, params, labels), details = detailsOf(spec, params, labels),
            fields = fieldsOf(spec, params),
        )
    }

    /**
     * The records a confirmed [card] is about, for the turn that continues after it (ADR 0023, amendment): the ones its
     * own record params name (the core resolved them to ids and labels when it built the card) and, for an operation that
     * creates one, the record whose [createdId] the shell reported. [createdId] is accepted only as a UUID, only for an
     * operation the catalogue says produces a record, and only as that type: the later write goes through the person's
     * own session, where the plugin's tenant filter answers "not found" for anything that is not this organization's.
     */
    internal fun recordsOf(card: ProposedAction, createdId: String?): List<AssistantEntity> {
        val spec = specs.firstOrNull { it.id == card.actionId } ?: return emptyList()
        if (spec.kind != AssistantActionKind.WRITE) return emptyList()
        val named = spec.params.mapNotNull { param ->
            val type = param.entity ?: return@mapNotNull null
            val id = card.params[param.name]?.toString() ?: return@mapNotNull null
            val label = card.details.firstOrNull { it.label == (param.label ?: param.name) }?.value
            entityOf(type, id, label)
        }
        val made = spec.produces?.let { produced ->
            val id = createdId?.takeIf { UUID_FORM.matches(it) }?.lowercase() ?: return@let null
            entityOf(produced.entity, id, card.params[produced.labelParam]?.toString())
        }
        return named + listOfNotNull(made)
    }

    private fun entityOf(type: String, id: String, label: String?): AssistantEntity? {
        // The name is what the person typed: one line, none of the card's own quotes, and short.
        val clean = label?.replace(CONTROL, " ")?.replace("«", "")?.replace("»", "")?.trim()?.take(MAX_ENTITY_LABEL)
        return if (clean.isNullOrBlank()) null else AssistantEntity(type, id, clean)
    }

    /** Whether the person can type [param] in the card: a `write` param that is neither personal nor part of the path. */
    private fun fillable(param: AssistantParamSpec, spec: AssistantActionSpec): Boolean {
        if (spec.kind != AssistantActionKind.WRITE || param.personal || param.entity != null) return false
        val request = spec.request ?: return false
        return request.method != "DELETE" && "{${param.name}}" !in request.path
    }

    /** The one kind of value the model cannot infer: a name or role of a person it was never told. */
    private fun isPersonName(param: AssistantParamSpec): Boolean = param.name == "owner"

    private fun fieldsOf(spec: AssistantActionSpec, params: Map<String, Any?>): List<ProposedField> =
        spec.params.filter { fillable(it, spec) }.map { param ->
            ProposedField(
                name = param.name,
                label = param.label ?: param.name,
                type = param.type.wireName,
                required = param.required,
                value = params[param.name],
                options = param.values.map { ProposedOption(it, param.valueLabels[it] ?: SummaryWords.show(it)) },
                minimum = param.minimum,
                maximum = param.maximum,
                maxLength = if (param.type == AssistantParamType.STRING) param.maxLength ?: AssistantParams.DEFAULT_MAX_STRING else null,
            )
        }

    /**
     * One line per validated param, in the spec's order: the catalogue's label and, for an enum, the catalogue's label
     * of the value; for a record, its name from [labels]. Built from the spec, never from AI text; a value without a
     * label is shown as given.
     */
    private fun detailsOf(
        spec: AssistantActionSpec,
        params: Map<String, Any?>,
        labels: Map<String, String>,
    ): List<ProposedDetail> =
        spec.params.filter { !it.personal && params[it.name] != null }.map { param ->
            val value = params.getValue(param.name).toString()
            ProposedDetail(param.label ?: param.name, labels[param.name] ?: param.valueLabels[value] ?: value)
        }

    /** The record of [type] that [value] names, by id or by a label only one of them has. */
    private fun referenced(type: String, value: Any?, entities: List<AssistantEntity>): AssistantEntity? {
        val named = (value as? String)?.trim() ?: return null
        val ofType = entities.filter { it.type == type }.distinctBy { it.id }
        return ofType.firstOrNull { it.id == named } ?: ofType.singleOrNull { it.label == named }
    }

    private fun check(param: AssistantParamSpec, value: Any, spec: AssistantActionSpec): Any? =
        AssistantParams.check(param, value, enumValues(param, spec))

    /** An enum's values; a `navigate` action's page only among those the caller may open. */
    private fun enumValues(param: AssistantParamSpec, spec: AssistantActionSpec): List<String> =
        if (spec.kind == AssistantActionKind.NAVIGATE && param.name == PAGE_PARAM) pagesAllowed(spec) else param.values

    private fun allowedVersion(spec: AssistantActionSpec): AssistantActionSpec? = when (spec.kind) {
        AssistantActionKind.WRITE -> spec.takeIf { it.permission?.let(::has) == true }
        AssistantActionKind.NAVIGATE -> {
            val pages = pagesAllowed(spec)
            if (pages.isEmpty()) null
            else spec.copy(params = spec.params.map { if (it.name == PAGE_PARAM) it.copy(values = pages) else it })
        }
    }

    private fun pagesAllowed(spec: AssistantActionSpec): List<String> {
        val declared = spec.params.firstOrNull { it.name == PAGE_PARAM }?.values.orEmpty()
        return declared.filter { page ->
            val permission = spec.pagePermissions[page] ?: spec.permission
            permission != null && has(permission)
        }
    }

    private fun has(permission: AssistantPermissionSpec) = permissions.has(permission.resource, permission.action)

    private fun paramOf(param: AssistantParamSpec, spec: AssistantActionSpec): Map<String, Any?> = buildMap {
        if (fillable(param, spec)) put("fillable", true)
        put("name", param.name)
        put("type", param.type.wireName)
        put("required", param.required)
        put("personal", param.personal)
        if (param.description.isNotBlank()) put("description", param.description)
        if (param.values.isNotEmpty()) put("values", param.values)
        param.minimum?.let { put("minimum", it) }
        param.maximum?.let { put("maximum", it) }
        param.maxLength?.let { put("maxLength", it) }
    }

    /** The core's sentence for the card: the spec's template, or the label and the values. Never the AI's own text. */
    private fun summaryOf(spec: AssistantActionSpec, params: Map<String, Any?>, labels: Map<String, String>): String {
        // A record's name is shown as it is, even when it reads like a catalogue value.
        fun shown(name: String) = labels[name] ?: SummaryWords.show(params[name])
        if (spec.params.any { it.required && !it.personal && params[it.name] == null }) {
            return "${spec.label}. Preencha os campos em falta no cartão.".take(MAX_SUMMARY)
        }
        val template = spec.summary ?: SummaryWords.templateOf(spec.id)
        val text = if (template != null) {
            PLACEHOLDER.replace(template) { shown(it.groupValues[1]) }
        } else {
            val details = params.keys.joinToString(", ") { "$it: ${shown(it)}" }
            if (details.isEmpty()) spec.label else "${spec.label} ($details)"
        }
        return text.take(MAX_SUMMARY)
    }

    private fun merge(): List<AssistantActionSpec> {
        val merged = LinkedHashMap<String, AssistantActionSpec>()
        fun add(spec: AssistantActionSpec, source: String) {
            when {
                !valid(spec) -> log.warn("Assistant action {} from {} skipped: invalid spec", spec.id, source)
                spec.id in merged -> log.warn("Assistant action {} from {} skipped: id already taken", spec.id, source)
                else -> merged[spec.id] = spec
            }
        }
        ActionCatalogue.load().forEach { add(it, "the catalogue") }
        for (provider in providers) {
            val contributed = try {
                provider.actions()
            } catch (error: RuntimeException) {
                log.warn("Assistant action provider {} failed ({}): skipped", provider.javaClass.simpleName, error.javaClass.simpleName)
                continue
            }
            contributed.forEach { add(it, provider.javaClass.simpleName) }
        }
        return merged.values.toList()
    }

    /** The limits of the AI contract (`context.assistant.actions`) and of what the core can fill in. */
    internal fun valid(spec: AssistantActionSpec): Boolean {
        if (!ID.matches(spec.id) || spec.label.isBlank() || spec.label.length > 120 || spec.description.length > 400) return false
        if (spec.params.size > 12 || spec.params.map { it.name }.toSet().size != spec.params.size) return false
        if (spec.params.any { it.name.isBlank() || it.name.length > 40 || it.description.length > 200 || it.values.size > 30 }) return false
        if (spec.params.any { it.values.any { v -> v.length > 60 } }) return false
        if (spec.params.any { (it.label?.length ?: 0) > 80 || it.valueLabels.any { (v, l) -> v !in it.values || l.isBlank() || l.length > 120 } }) return false
        if (spec.params.any { it.type == AssistantParamType.ENUM && it.values.isEmpty() }) return false
        if (spec.params.any { it.entity != null && !isReference(it, spec) }) return false
        if (spec.produces != null && !producesARecord(spec, spec.produces!!)) return false
        return when (spec.kind) {
            AssistantActionKind.NAVIGATE ->
                spec.request == null && spec.params.any { it.name == PAGE_PARAM && it.type == AssistantParamType.ENUM } &&
                    (spec.permission != null || spec.pagePermissions.isNotEmpty())
            AssistantActionKind.WRITE -> {
                val request = spec.request
                val placeholders = request?.let { PLACEHOLDER.findAll(it.path).map { m -> m.groupValues[1] }.toSet() }.orEmpty()
                request != null && spec.permission != null && request.method in METHODS && request.path.startsWith("/") &&
                    placeholders.all { name -> spec.params.any { it.name == name && !it.personal && it.required } }
            }
        }
    }

    /** A `POST` whose record is named by one of its own typed params: that is what the card shows afterwards. */
    private fun producesARecord(spec: AssistantActionSpec, produced: AssistantProducedRecord) =
        spec.kind == AssistantActionKind.WRITE && spec.request?.method == "POST" && ENTITY_TYPE.matches(produced.entity) &&
            spec.params.any { it.name == produced.labelParam && it.type == AssistantParamType.STRING && !it.personal && it.entity == null }

    private fun isReference(param: AssistantParamSpec, spec: AssistantActionSpec) =
        spec.kind == AssistantActionKind.WRITE && param.type == AssistantParamType.STRING && !param.personal &&
            !param.entity.isNullOrBlank()

    companion object {
        const val MAX_PROPOSALS = 3
        /** Operations about the signed-in person's own data: meaningless for a client (ADR 0030). */
        val PORTFOLIO_EXCLUDED = setOf("mark-notifications-read", "mark-notification-read")
        const val PROPOSAL_PREFIX = "propose_"
        private const val MAX_TOOL_NAME = 64
        private const val UNAVAILABLE = "this operation is not available"
        private const val PROPOSAL_INTRO = "Propose this operation in a card; nothing runs until the person confirms. " +
            "Fill every parameter with a sensible value inferred from their words and the tool results; " +
            "they can edit it in the card. "
        private const val FILL_NOTE = "Always give a sensible proposed value; the person can edit it in the card."
        private const val PERSON_NOTE = "Only when the person or a tool result named who; never invent one. They choose it in the card."
        private val DOT_SEGMENTS = setOf(".", "..")
        /** The AI contract's `context.assistant.actions` maxItems. */
        const val MAX_CONTEXT_ACTIONS = 64
        private const val MAX_SUMMARY = 300
        private const val MAX_ENTITY_LABEL = 120
        private val CONTROL = Regex("\\s+|\\p{Cntrl}")
        private val UUID_FORM = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
        private const val PAGE_PARAM = "page"
        private val ENTITY_TYPE = Regex("^[a-z][a-z0-9_]{0,63}$")
        private val ID = Regex("^[a-z][a-z0-9-]{0,63}$")
        private val PLACEHOLDER = Regex("\\{([A-Za-z][A-Za-z0-9]*)}")
        private val METHODS = setOf("POST", "PUT", "PATCH", "DELETE")
    }
}

/** Reads `contracts/assistant/actions.v4.yaml` (v1 to v3 stay published, unchanged, for reference) from the jar (RNF18: data, not code). */
internal object ActionCatalogue {
    private const val RESOURCE = "contracts/assistant/actions.v4.yaml"

    fun load(): List<AssistantActionSpec> {
        val resource = ClassPathResource(RESOURCE)
        require(resource.exists()) { "No assistant action catalogue $RESOURCE" }
        val root = resource.inputStream.use { YAMLMapper.builder().build().readTree(it) }
        return root.get("actions").toList().map(::specOf)
    }

    private fun specOf(node: JsonNode): AssistantActionSpec = AssistantActionSpec(
        id = node.get("id").asString(),
        kind = requireNotNull(AssistantActionKind.of(node.get("kind").asString())) { "unknown action kind" },
        label = node.get("label").asString(),
        description = node.get("description").asString(),
        permission = node.get("permission")?.let(::permissionOf),
        request = node.get("request")?.let { AssistantRequestSpec(it.get("method").asString(), it.get("path").asString()) },
        params = node.get("params").orEmpty().map(::paramOf),
        pagePermissions = node.get("pagePermissions")?.properties().orEmpty().associate { (page, permission) -> page to permissionOf(permission) },
        summary = node.get("summary")?.asString(),
        produces = node.get("produces")?.let { AssistantProducedRecord(it.get("entity").asString(), it.get("label").asString()) },
    )

    private fun permissionOf(node: JsonNode) = AssistantPermissionSpec(node.get("resource").asString(), node.get("action").asString())

    private fun paramOf(node: JsonNode) = AssistantParamSpec(
        name = node.get("name").asString(),
        type = requireNotNull(AssistantParamType.of(node.get("type").asString())) { "unknown param type" },
        required = node.get("required")?.asBoolean() ?: false,
        personal = node.get("personal")?.asBoolean() ?: false,
        description = node.get("description")?.asString().orEmpty(),
        values = node.get("values").orEmpty().map { it.asString() },
        minimum = node.get("minimum")?.asInt(),
        maximum = node.get("maximum")?.asInt(),
        maxLength = node.get("maxLength")?.asInt(),
        label = node.get("label")?.asString(),
        valueLabels = node.get("valueLabels")?.properties().orEmpty().associate { (value, label) -> value to label.asString() },
    )

    private fun JsonNode?.orEmpty(): List<JsonNode> = this?.toList().orEmpty()
}

/** Portuguese words for the catalogue's enum values, and the card sentence of each catalogue action. */
internal object SummaryWords {
    private val VALUES = mapOf(
        "low" to "baixa", "medium" to "média", "high" to "alta",
        "server" to "servidor", "network" to "rede", "application" to "aplicação", "database" to "base de dados",
        "equipment" to "equipamento", "cloud-service" to "serviço na nuvem", "storage" to "armazenamento",
        "ot-system" to "sistema industrial (OT)", "vendor" to "fornecedor", "other" to "outro",
        "nis2-qnrcs" to "NIS2/QNRCS", "soc-cmm" to "SOC-CMM",
        "dashboard" to "Painel", "assets" to "Ativos", "risks" to "Riscos", "assessment" to "Avaliação",
        "assessment/results" to "Resultados da avaliação", "tasks" to "Tarefas", "team" to "Equipa",
        "organization" to "Organização", "organization/scope" to "Âmbito regulatório", "notifications" to "Notificações",
        "traceability" to "Rastreabilidade", "history" to "Histórico",
        "assessment/review" to "Validação da avaliação", "roadmap" to "Plano de ação",
        "audit-readiness" to "Prontidão para auditoria", "integrations" to "Integrações", "vendor" to "fornecedor",
    )

    private val TEMPLATES = mapOf(
        "open-page" to "Abrir a página «{page}».",
        "create-asset" to "Registar o ativo «{name}» (tipo: {type}, criticidade: {criticality}, responsável: {owner}).",
        "create-service" to "Registar o serviço crítico «{name}» (criticidade: {criticality}, responsável: {owner}).",
        "create-risk" to "Registar o risco «{threat}» (probabilidade {likelihood} de 5, impacto {impact} de 5).",
        "start-assessment" to "Iniciar uma avaliação de {framework}.",
        "invite-analyst" to "Convidar um colega como analista. Indique o e-mail antes de confirmar.",
        "mark-notifications-read" to "Marcar todas as suas notificações como lidas.",
    )

    fun templateOf(actionId: String): String? = TEMPLATES[actionId]

    fun show(value: Any?): String = when (value) {
        null -> "-"
        is String -> VALUES[value] ?: value
        else -> value.toString()
    }
}
