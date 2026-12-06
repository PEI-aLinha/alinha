package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import pt.alinha.core.aigateway.AiDraft
import pt.alinha.pluginapi.TenantId
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class IssuedDraftsTest {

    @Test
    fun `drafts issued from several threads are each found for their own tenant`() {
        val issued = IssuedDrafts()
        val pool = Executors.newFixedThreadPool(8)
        try {
            val tasks = List(500) {
                Callable {
                    val tenant = TenantId(UUID.randomUUID())
                    val draft = AiDraft("Rascunho", "model", "v1", listOf("R-1"), Instant.EPOCH)
                    issued.add(draft, tenant)
                    issued.tenantOf(draft) == tenant && issued.tenantOf(draft.copy()) == null
                }
            }

            assertThat(pool.invokeAll(tasks).map { it.get() }).containsOnly(true)
        } finally {
            pool.shutdownNow()
        }
    }
}
