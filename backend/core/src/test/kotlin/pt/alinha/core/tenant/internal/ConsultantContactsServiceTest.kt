package pt.alinha.core.tenant.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pt.alinha.pluginapi.TenantId
import java.util.UUID

class ConsultantContactsServiceTest {
    private val tenants = JwtTenantContext()
    private val identity = FakeConsultantIdentity()
    private val contacts = ConsultantContactsService(tenants, identity)

    private val client = TenantId(UUID.randomUUID())
    private val otherClient = TenantId(UUID.randomUUID())

    @Test
    fun `gives the emails of the current tenant's consultants only, by subject`() {
        // Arrange
        identity.pool["marta"] = mutableSetOf(client, otherClient)
        identity.emails["marta"] = "marta@alinha.pt"
        identity.pool["joao"] = mutableSetOf(otherClient)
        identity.emails["joao"] = "joao@alinha.pt"

        // Act
        val emails = tenants.runAs(client) { contacts.consultantEmails() }

        // Assert
        assertThat(emails).containsExactlyEntriesOf(mapOf("marta" to "marta@alinha.pt"))
    }

    @Test
    fun `skips a consultant whose account has no email`() {
        identity.pool["marta"] = mutableSetOf(client)

        val emails = tenants.runAs(client) { contacts.consultantEmails() }

        assertThat(emails).isEmpty()
    }

    @Test
    fun `needs a tenant`() {
        assertThrows<IllegalStateException> { contacts.consultantEmails() }
    }

    @Test
    fun `an identity provider failure propagates instead of reading as no consultant`() {
        identity.afterListing = { error("identity provider down") }

        assertThrows<IllegalStateException> { tenants.runAs(client) { contacts.consultantEmails() } }
    }
}
