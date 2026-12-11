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

    private fun isControl(c: Char) = Character.isISOControl(c) && c != '\n' && c != '\t'
}
