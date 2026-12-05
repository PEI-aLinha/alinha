package pt.alinha.core.aigateway.internal

import pt.alinha.core.aigateway.AiDraft
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.HexFormat
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Seals the drafts the gateway checked with an HMAC under a key that exists only in this process, so that
 * `recordProvenance` can tell them from a draft built or edited by a caller. Stateless: nothing to evict.
 */
@org.springframework.stereotype.Component
class DraftSeals(key: ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }) {
    private val secret = SecretKeySpec(key, ALGORITHM)

    fun seal(draft: AiDraft): AiDraft = draft.copy(seal = mac(draft))

    fun valid(draft: AiDraft): Boolean =
        draft.seal.isNotEmpty() && MessageDigest.isEqual(draft.seal.toByteArray(), mac(draft).toByteArray())

    private fun mac(draft: AiDraft): String {
        val mac = Mac.getInstance(ALGORITHM).apply { init(secret) }
        // Length-prefixed fields: no two different drafts share the same input.
        listOf(
            draft.text, draft.model, draft.promptVersion, draft.generatedAt.toString(),
            draft.aiGenerated.toString(), draft.requiresHumanReview.toString(),
        ).plus(draft.sources).forEach {
            val bytes = it.toByteArray()
            mac.update(bytes.size.toString().toByteArray())
            mac.update(':'.code.toByte())
            mac.update(bytes)
        }
        mac.update(draft.sources.size.toString().toByteArray())
        draft.items.forEach { item ->
            listOf(item.actionId, item.rank?.toString() ?: "-", item.rationale).plus(item.sources).forEach {
                val bytes = it.toByteArray()
                mac.update(bytes.size.toString().toByteArray())
                mac.update(':'.code.toByte())
                mac.update(bytes)
            }
            mac.update(item.sources.size.toString().toByteArray())
        }
        return HexFormat.of().formatHex(mac.doFinal())
    }

    private companion object {
        const val ALGORITHM = "HmacSHA256"
    }
}
