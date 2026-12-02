package pt.alinha.core.tenant.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pt.alinha.pluginapi.TenantId
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

class ConsultantContactsServiceTest {
    private val tenants = JwtTenantContext()
    private val identity = FakeConsultantIdentity()
    private val clock = MutableClock()
    private var listings = 0
    private val contacts = ConsultantContactsService(tenants, identity, clock)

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

    @Test
    fun `shares one listing between tenants for a minute`() {
        givenConsultant("marta", client)
        givenConsultant("joao", otherClient)
        countListings()

        tenants.runAs(client) { contacts.consultantEmails() }
        clock.advance(CONSULTANT_ROSTER_TTL.minusSeconds(1))
        val emails = tenants.runAs(otherClient) { contacts.consultantEmails() }

        assertThat(emails.keys).containsExactly("joao")
        assertThat(listings).isEqualTo(1)
    }

    @Test
    fun `lists again once the listing is a minute old`() {
        givenConsultant("marta", client)
        countListings()
        tenants.runAs(client) { contacts.consultantEmails() }
        identity.emails["marta"] = "marta.new@alinha.pt"

        clock.advance(CONSULTANT_ROSTER_TTL)
        val emails = tenants.runAs(client) { contacts.consultantEmails() }

        assertThat(emails).containsEntry("marta", "marta.new@alinha.pt")
        assertThat(listings).isEqualTo(2)
    }

    @Test
    fun `lists again at once when the cached listing has nobody for the tenant, so a new assignment is seen`() {
        givenConsultant("marta", otherClient)
        countListings()
        tenants.runAs(otherClient) { contacts.consultantEmails() }
        identity.pool.getValue("marta") += client

        val emails = tenants.runAs(client) { contacts.consultantEmails() }

        assertThat(emails.keys).containsExactly("marta")
        assertThat(listings).isEqualTo(2)
    }

    @Test
    fun `does not keep a failed listing`() {
        givenConsultant("marta", client)
        identity.afterListing = { error("identity provider down") }
        assertThrows<IllegalStateException> { tenants.runAs(client) { contacts.consultantEmails() } }
        identity.afterListing = {}

        val emails = tenants.runAs(client) { contacts.consultantEmails() }

        assertThat(emails.keys).containsExactly("marta")
    }

    private fun givenConsultant(subject: String, tenant: TenantId) {
        identity.pool[subject] = mutableSetOf(tenant)
        identity.emails[subject] = "$subject@alinha.pt"
    }

    private fun countListings() {
        identity.afterListing = { listings++ }
    }
}

private class MutableClock(private var now: Instant = Instant.parse("2026-12-01T10:00:00Z")) : Clock() {
    fun advance(by: java.time.Duration) {
        now = now.plus(by)
    }

    override fun instant(): Instant = now

    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId): Clock = this
}
