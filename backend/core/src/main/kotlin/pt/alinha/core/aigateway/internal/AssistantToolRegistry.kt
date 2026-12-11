package pt.alinha.core.aigateway.internal

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import pt.alinha.core.aigateway.AssistantCaller
import pt.alinha.core.aigateway.AssistantParamSpec
import pt.alinha.core.aigateway.AssistantParamType
import pt.alinha.core.aigateway.AssistantTool
import pt.alinha.core.aigateway.AssistantToolSpec

/** A tool bean with the spec the core checked; the spec is read once, so it cannot change after the check. */
class RegisteredTool(val spec: AssistantToolSpec, private val tool: AssistantTool) {
    /** What the assistant cites, `org:list-assets` for `list_assets`; a repeat gets a number. */
    val sectionId: String = OrganizationContextCollector.SOURCE_PREFIX + spec.name.replace('_', '-')

    fun call(caller: AssistantCaller, args: Map<String, Any?>) = tool.call(caller, args)

    /** The tool as `POST /v1/agent/turns` offers it: `parameters` is a JSON Schema built from the params. */
    fun definition(): Map<String, Any?> = mapOf(
        "name" to spec.name,
        "description" to spec.description,
        "parameters" to mapOf(
            "type" to "object",
            "properties" to spec.params.associate { it.name to schemaOf(it) },
            "required" to spec.params.filter { it.required }.map { it.name },
            "additionalProperties" to false,
        ),
    )

    private fun schemaOf(param: AssistantParamSpec): Map<String, Any?> = buildMap {
        put("type", if (param.type == AssistantParamType.INTEGER) "integer" else "string")
        if (param.description.isNotBlank()) put("description", param.description)
        when (param.type) {
            AssistantParamType.ENUM -> put("enum", param.values)
            AssistantParamType.INTEGER -> {
                param.minimum?.let { put("minimum", it) }
                param.maximum?.let { put("maximum", it) }
            }
            AssistantParamType.STRING -> put("maxLength", param.maxLength ?: AssistantParams.DEFAULT_MAX_STRING)
        }
    }
}

/**
 * Every [AssistantTool] bean with a valid spec (ADR 0023). One that breaks a rule, repeats a name or fails to give its
 * spec is skipped and logged: a plugin's mistake never fails an answer.
 */
@Component
class AssistantToolRegistry(private val tools: List<AssistantTool>) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val registered: Map<String, RegisteredTool> by lazy { register() }

    /** The tools the caller has the permission for, in name order, at most [MAX_TOOLS]. */
    fun offered(caller: AssistantCaller): List<RegisteredTool> = registered.values
        .filter { caller.can(it.spec.permission.resource, it.spec.permission.action) }
        .sortedBy { it.spec.name }
        .take(MAX_TOOLS)

    fun find(name: String): RegisteredTool? = registered[name]

    fun isSectionId(id: String): Boolean = registered.values.any { it.sectionId == id }

    /** The label of the tool a stored `org:<id>` came from, numbered (`org:list-assets-2`) or not; null for none. */
    fun labelOf(sectionId: String): String? {
        val byId = registered.values.associateBy { it.sectionId }
        return (byId[sectionId] ?: byId[sectionId.replace(NUMBERED, "")])?.spec?.label
    }

    private fun register(): Map<String, RegisteredTool> {
        val found = LinkedHashMap<String, RegisteredTool>()
        for (tool in tools) {
            val source = tool.javaClass.simpleName
            val spec = try {
                tool.spec
            } catch (error: RuntimeException) {
                log.warn("Assistant tool {} failed ({}): skipped", source, error.javaClass.simpleName)
                continue
            }
            when {
                !valid(spec) -> log.warn("Assistant tool from {} skipped: invalid spec", source)
                spec.name in found -> log.warn("Assistant tool {} from {} skipped: name already taken", spec.name, source)
                else -> found[spec.name] = RegisteredTool(spec, tool)
            }
        }
        if (found.size > MAX_TOOLS) log.warn("{} assistant tools: a caller is offered at most {}", found.size, MAX_TOOLS)
        return found
    }

    /** The AI contract's limits, and no personal param. */
    private fun valid(spec: AssistantToolSpec): Boolean =
        NAME.matches(spec.name) &&
            spec.label.isNotBlank() && spec.label.length <= MAX_LABEL &&
            spec.description.isNotBlank() && spec.description.length <= MAX_DESCRIPTION &&
            spec.permission.resource.isNotBlank() && spec.permission.action.isNotBlank() &&
            spec.params.size <= MAX_PARAMS && spec.params.map { it.name }.toSet().size == spec.params.size &&
            spec.params.all(::valid)

    private fun valid(param: AssistantParamSpec): Boolean =
        !param.personal && param.name.isNotBlank() && param.name.length <= MAX_PARAM_NAME &&
            param.description.length <= MAX_PARAM_DESCRIPTION &&
            param.values.size <= MAX_VALUES && param.values.all { it.length <= MAX_VALUE } &&
            (param.type != AssistantParamType.ENUM || param.values.isNotEmpty())

    companion object {
        /** The contract's `AgentTurnRequest.tools` maxItems. */
        const val MAX_TOOLS = 24
        private const val MAX_LABEL = 120
        private const val MAX_DESCRIPTION = 500
        private const val MAX_PARAMS = 12
        private const val MAX_PARAM_NAME = 40
        private const val MAX_PARAM_DESCRIPTION = 200
        private const val MAX_VALUES = 30
        private const val MAX_VALUE = 60
        private val NAME = Regex("^[a-z][a-z0-9_]{0,63}$")
        private val NUMBERED = Regex("-\\d+$")
    }
}
