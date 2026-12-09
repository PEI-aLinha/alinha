package pt.alinha.core.aigateway.internal

import pt.alinha.core.aigateway.AiDraftRejectedException
import pt.alinha.core.aigateway.AiDraftRejection

/**
 * The audit details of an answer the output checks refused: the reason, and the model and prompt version the AI Service
 * said it used. Never the question or the answer. A rejected body is the one case where nothing in it passed the
 * contract, so the model and prompt version go through [safeReference] before they reach the INSERT-only audit table.
 */
internal object AiRejections {
    const val ASSISTANT_REJECTED = "ai.assistant-rejected"

    /** The rejections that mean the AI Service is broken, not that the law does not cover the question. */
    val BROKEN_SERVICE = setOf(AiDraftRejection.INVALID_FORMAT, AiDraftRejection.NOT_LABELLED)

    /** A model or prompt reference: letters, digits and `._:/@+-` only, and short. */
    private val REFERENCE = Regex("[A-Za-z0-9][A-Za-z0-9._:/@+-]*")
    private const val MAX_REFERENCE_CHARS = 100

    fun details(rejected: AiDraftRejectedException): Map<String, Any?> = mapOf(
        "reason" to rejected.reason.name.lowercase(),
        "model" to safeReference(rejected.model),
        "promptVersion" to safeReference(rejected.promptVersion),
    )

    /** Only a short, reference-shaped value is kept; anything else becomes null. */
    fun safeReference(value: String?): String? =
        value?.trim()?.takeIf { it.length <= MAX_REFERENCE_CHARS && REFERENCE.matches(it) }
}
