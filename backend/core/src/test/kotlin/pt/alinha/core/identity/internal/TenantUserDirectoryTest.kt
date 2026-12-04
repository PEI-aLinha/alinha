package pt.alinha.core.identity.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.web.ErrorResponseException
import org.springframework.web.client.ResourceAccessException
import pt.alinha.core.identity.DisplayName
import pt.alinha.core.identity.DisplayNameKind
import pt.alinha.core.identity.UserDirectory
import pt.alinha.core.tenant.TenantContext
import pt.alinha.core.tenant.internal.DirectoryAccount
import pt.alinha.core.tenant.internal.IdentityAccounts
import pt.alinha.pluginapi.DomainEvent
import pt.alinha.pluginapi.TenantId
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

private val TENANT = TenantId(UUID.fromString("11111111-1111-4111-8111-111111111111"))
private val OTHER = TenantId(UUID.fromString("22222222-2222-4222-8222-222222222222"))

private class MovableTenant(var tenant: TenantId) : TenantContext {
    override fun current() = tenant
    override fun <T> runAs(tenantId: TenantId, block: () -> T): T = error("not used")
    override fun <T> runAs(event: DomainEvent, block: () -> T): T = error("not used")
}

/** Accounts in memory; counts lookups and can be told to fail. */
private class FakeAccounts : IdentityAccounts {
    val accounts = mutableMapOf<String, DirectoryAccount>()
    val lookups = mutableListOf<String>()
    var failure: RuntimeException? = null
    val listings = mutableListOf<TenantId>()

    override fun accountsIn(tenantId: TenantId): List<DirectoryAccount> {
        listings += tenantId
        failure?.let { throw it }
        return accounts.values.filter { it.tenantId == tenantId || tenantId in it.assignedTenants }
    }

    override fun account(subject: String): DirectoryAccount? {
        lookups += subject
        failure?.let { throw it }
        return accounts[subject]
    }
}

private class FakeRelations(var related: Map<TenantId, Set<String>> = emptyMap()) : TenantRelations {
    override fun related(tenant: TenantId, subjects: Set<String>) = related[tenant].orEmpty().intersect(subjects)
}

private class MovableClock(var now: Instant = Instant.parse("2026-12-01T10:00:00Z")) : Clock() {
    override fun instant() = now
    override fun getZone() = ZoneOffset.UTC
    override fun withZone(zone: java.time.ZoneId?) = this
}

class TenantUserDirectoryTest {
    private val accounts = FakeAccounts()
    private val relations = FakeRelations()
    private val clock = MovableClock()
    private val tenants = MovableTenant(TENANT)
    private val directory = TenantUserDirectory(tenants, relations, accounts, clock)

    private fun person(name: String) = DisplayName(name, DisplayNameKind.PERSON)
    private val removed = DisplayName("Utilizador removido", DisplayNameKind.REMOVED)

    @Test
    fun `system is shown as Sistema without asking the identity provider`() {
        assertThat(directory.names(listOf("system"))).containsExactlyEntriesOf(
            mapOf("system" to DisplayName("Sistema", DisplayNameKind.SYSTEM)),
        )
        assertThat(accounts.lookups).isEmpty()
    }

    @Test
    fun `a member of the current organization is shown by name`() {
        accounts.accounts["ana"] = DirectoryAccount("ana", "Ana Silva", TENANT, emptySet())

        assertThat(directory.names(listOf("ana"))).containsEntry("ana", person("Ana Silva"))
    }

    @Test
    fun `a consultant assigned to the current organization is shown by name`() {
        accounts.accounts["joao"] = DirectoryAccount("joao", "João Costa", null, setOf(OTHER, TENANT))

        assertThat(directory.names(listOf("joao"))).containsEntry("joao", person("João Costa"))
    }

    @Test
    fun `someone who acted in the organization before is still shown by name`() {
        accounts.accounts["rui"] = DirectoryAccount("rui", "Rui Sá", null, emptySet()) // removed analyst, own account now
        relations.related = mapOf(TENANT to setOf("rui"))

        assertThat(directory.names(listOf("rui"))).containsEntry("rui", person("Rui Sá"))
    }

    @Test
    fun `a subject of another organization is not resolved`() {
        accounts.accounts["eva"] = DirectoryAccount("eva", "Eva Lopes", OTHER, emptySet())
        relations.related = mapOf(OTHER to setOf("eva"))

        val names = directory.names(listOf("eva"))

        assertThat(names).containsEntry("eva", removed)
        assertThat(names.values.map { it.name }).doesNotContain("Eva Lopes")
    }

    @Test
    fun `a deleted account is shown as Utilizador removido`() {
        relations.related = mapOf(TENANT to setOf("gone"))

        assertThat(directory.names(listOf("gone"))).containsEntry("gone", removed)
    }

    @Test
    fun `an account without a name is never shown by its id`() {
        accounts.accounts["nameless"] = DirectoryAccount("nameless", null, TENANT, emptySet())

        assertThat(directory.names(listOf("nameless")))
            .containsEntry("nameless", DisplayName("Utilizador sem nome", DisplayNameKind.PERSON))
    }

    @Test
    fun `answers every subject asked for once`() {
        accounts.accounts["ana"] = DirectoryAccount("ana", "Ana Silva", TENANT, emptySet())

        relations.related = mapOf(TENANT to setOf("gone"))

        val names = directory.names(listOf("ana", "ana", "system", "x", "gone"))

        assertThat(names.keys).containsExactlyInAnyOrder("ana", "system", "x", "gone")
        assertThat(accounts.lookups).containsExactly("gone")
        assertThat(accounts.listings).containsExactly(TENANT)
    }

    @Test
    fun `nothing asked, nothing looked up`() {
        assertThat(directory.names(emptyList())).isEmpty()
        assertThat(accounts.lookups).isEmpty()
    }

    @Test
    fun `a full batch of unrelated subjects costs one listing and no lookup per subject`() {
        repeat(3) { round -> directory.names((1..UserDirectory.MAX_SUBJECTS).map { "random-$round-$it" }) }

        assertThat(accounts.lookups).isEmpty()
        assertThat(accounts.listings).containsExactly(TENANT)
    }

    @Test
    fun `accounts are cached for a short time`() {
        accounts.accounts["ana"] = DirectoryAccount("ana", "Ana Silva", TENANT, emptySet())
        accounts.accounts["rui"] = DirectoryAccount("rui", "Rui Sá", null, emptySet())
        relations.related = mapOf(TENANT to setOf("rui"))

        directory.names(listOf("ana", "rui"))
        directory.names(listOf("ana", "rui"))
        assertThat(accounts.lookups).hasSize(1)
        assertThat(accounts.listings).hasSize(1)

        clock.now = clock.now.plus(Duration.ofMinutes(2))
        directory.names(listOf("ana", "rui"))
        assertThat(accounts.lookups).hasSize(2)
        assertThat(accounts.listings).hasSize(2)
    }

    @Test
    fun `the cache never resolves a subject for another organization`() {
        accounts.accounts["eva"] = DirectoryAccount("eva", "Eva Lopes", OTHER, emptySet())
        relations.related = mapOf(OTHER to setOf("eva"))
        tenants.tenant = OTHER
        assertThat(directory.names(listOf("eva"))).containsEntry("eva", person("Eva Lopes"))

        tenants.tenant = TENANT
        assertThat(directory.names(listOf("eva"))).containsEntry("eva", removed)
        assertThat(accounts.lookups).hasSize(1)
    }

    @Test
    fun `an identity provider failure is a 503 with a code and Retry-After`() {
        accounts.failure = ResourceAccessException("connection refused")

        val error = assertThrows<ErrorResponseException> { directory.names(listOf("ana")) }

        assertThat(error.statusCode).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
        assertThat(error.body.properties).containsEntry("code", "IDENTITY_UNAVAILABLE")
        assertThat(error.headers.getFirst(HttpHeaders.RETRY_AFTER)).isNotBlank()
    }

    @Test
    fun `refuses more subjects than one call may ask for`() {
        assertThrows<IllegalArgumentException> {
            directory.names((0..UserDirectory.MAX_SUBJECTS).map { "s$it" })
        }
    }
}
