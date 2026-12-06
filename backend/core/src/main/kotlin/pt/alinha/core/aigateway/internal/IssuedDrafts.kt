package pt.alinha.core.aigateway.internal

import pt.alinha.core.aigateway.AiDraft
import pt.alinha.pluginapi.TenantId
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference

/**
 * The drafts the gateway returned and the tenant each was made for, until the caller drops them. Drafts are matched by
 * identity, not by `equals`: a look-alike built by hand is another object. Held weakly, so nothing has to remove them.
 */
internal class IssuedDrafts {
    private val dropped = ReferenceQueue<AiDraft>()
    private val tenants = HashMap<Key, TenantId>()

    @Synchronized
    fun add(draft: AiDraft, tenant: TenantId) {
        purge()
        tenants[Key(draft, dropped)] = tenant
    }

    /** The tenant [draft] was returned to, or null when this object was never returned. */
    @Synchronized
    fun tenantOf(draft: AiDraft): TenantId? {
        purge()
        return tenants[Key(draft, null)]
    }

    private fun purge() {
        generateSequence { dropped.poll() }.forEach { tenants.remove(it) }
    }

    private class Key(draft: AiDraft, queue: ReferenceQueue<AiDraft>?) : WeakReference<AiDraft>(draft, queue) {
        private val hash = System.identityHashCode(draft)

        override fun hashCode() = hash

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            val referent = get() ?: return false
            return other is Key && other.get() === referent
        }
    }
}
