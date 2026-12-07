package pt.alinha.core.tenant.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pt.alinha.core.tenant.ConsultantContact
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
    fun `gives the current tenant's consultants with their emergency phone, even without an email`() {
        identity.pool["marta"] = mutableSetOf(client)
        identity.emails["marta"] = "marta@alinha.pt"
        identity.phones["marta"] = "+351912345678"
        identity.pool["joao"] = mutableSetOf(client)
        identity.pool["ines"] = mutableSetOf(otherClient)
        identity.phones["ines"] = "+351934567890"

        val consultants = tenants.runAs(client) { contacts.consultants() }

        assertThat(consultants).containsExactlyInAnyOrder(
            ConsultantContact("marta", "marta@alinha.pt", "+351912345678"),
            ConsultantContact("joao", null, null),
        )
    }

    @Test
    fun `the identity provider is listed once per tenant`() {
        identity.pool["marta"] = mutableSetOf(client)

        tenants.runAs(client) { contacts.consultants() }
        tenants.runAs(client) { contacts.consultants() }

        assertThat(identity.listings.get()).isEqualTo(1)
    }

    @Test
    fun `evicting a tenant reads the group again`() {
        identity.pool["marta"] = mutableSetOf(client)
        tenants.runAs(client) { contacts.consultants() }

        contacts.evict(client)
        tenants.runAs(client) { contacts.consultants() }

        assertThat(identity.listings.get()).isEqualTo(2)
    }

    @Test
    fun `printing a contact never shows the email or the phone`() {
        val printed = ConsultantContact("marta", "marta@alinha.pt", "+351912345678").toString()

        assertThat(printed).contains("marta").doesNotContain("marta@alinha.pt", "+351912345678")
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
