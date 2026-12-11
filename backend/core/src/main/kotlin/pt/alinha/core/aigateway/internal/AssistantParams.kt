package pt.alinha.core.aigateway.internal

import pt.alinha.core.aigateway.AssistantParamSpec
import pt.alinha.core.aigateway.AssistantParamType

/** The check of one value a model wrote against its declaration: for proposed actions (ADR 0019) and tools (0023). */
internal object AssistantParams {
    const val DEFAULT_MAX_STRING = 500

    /** The value when it fits [param]'s declaration (nothing is coerced or cut), null otherwise. */
    fun check(param: AssistantParamSpec, value: Any, enumValues: List<String> = param.values): Any? = when (param.type) {
        AssistantParamType.STRING -> (value as? String)?.trim()?.takeIf {
            it.isNotEmpty() && it.length <= (param.maxLength ?: DEFAULT_MAX_STRING) && it.none(::isControl)
        }
        // Only types a Long holds exactly: toLong() would wrap a BigInteger into the bounds.
        AssistantParamType.INTEGER -> (value as? Number)?.takeIf { it is Int || it is Long || it is Short || it is Byte }?.toLong()?.takeIf {
            it >= (param.minimum ?: Int.MIN_VALUE) && it <= (param.maximum ?: Int.MAX_VALUE)
        }?.toInt()
        AssistantParamType.ENUM -> (value as? String)?.takeIf { it in enumValues }
    }

    /** The JSON Schema of a param, for a tool the model may call (`enum` over [enumValues]). */
    fun schema(param: AssistantParamSpec, enumValues: List<String> = param.values): Map<String, Any?> = buildMap {
        put("type", if (param.type == AssistantParamType.INTEGER) "integer" else "string")
        if (param.description.isNotBlank()) put("description", param.description)
        when (param.type) {
            AssistantParamType.ENUM -> put("enum", enumValues)
            AssistantParamType.INTEGER -> {
                param.minimum?.let { put("minimum", it) }
                param.maximum?.let { put("maximum", it) }
            }
            AssistantParamType.STRING -> put("maxLength", param.maxLength ?: DEFAULT_MAX_STRING)
        }
    }

    /**
     * What a model meant: it writes "nothing" as "" or "null" and numbers as text, so those are read as what they mean.
     * Anything else is returned as given, for [check] to judge.
     */
    fun written(param: AssistantParamSpec, value: Any?): Any? = when {
        value !is String -> value
        value.isBlank() || value.trim().equals("null", ignoreCase = true) -> null
        param.type == AssistantParamType.INTEGER -> value.trim().toLongOrNull() ?: value
        else -> value
    }

    /** What [param] accepts, as a phrase for the model (never a value it sent). */
    fun expected(param: AssistantParamSpec, enumValues: List<String> = param.values): String = when (param.type) {
        AssistantParamType.STRING -> "text of at most ${param.maxLength ?: DEFAULT_MAX_STRING} characters"
        AssistantParamType.INTEGER -> "a whole number from ${param.minimum ?: Int.MIN_VALUE} to ${param.maximum ?: Int.MAX_VALUE}"
        AssistantParamType.ENUM -> "one of: ${enumValues.joinToString(", ")}"
    }

    private fun isControl(c: Char) = Character.isISOControl(c) && c != '\n' && c != '\t'
}
