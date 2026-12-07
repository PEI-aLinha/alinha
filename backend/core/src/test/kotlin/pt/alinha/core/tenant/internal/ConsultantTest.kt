package pt.alinha.core.tenant.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import pt.alinha.pluginapi.TenantId
import java.util.UUID

class ConsultantTest {
    @Test
    fun `printing a consultant never shows the email`() {
        val tenant = TenantId(UUID.randomUUID())

        val printed = Consultant("marta-sub", setOf(tenant), "marta@alinha.pt").toString()

        assertThat(printed).doesNotContain("marta@alinha.pt").contains("marta-sub", tenant.value.toString(), "email=***")
    }

    @Test
    fun `printing a consultant never shows the emergency phone`() {
        val printed = Consultant("marta-sub", emptySet(), emergencyPhone = "+351912345678").toString()

        assertThat(printed).doesNotContain("+351912345678").contains("emergencyPhone=***")
    }

    @Test
    fun `printing a consultant without email says so`() {
        assertThat(Consultant("marta-sub", emptySet()).toString()).contains("email=null")
    }
}
