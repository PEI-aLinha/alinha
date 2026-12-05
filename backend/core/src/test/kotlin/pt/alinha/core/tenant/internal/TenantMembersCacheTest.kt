package pt.alinha.core.tenant.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import pt.alinha.pluginapi.TenantId
import java.time.Clock
import java.util.UUID

class TenantMembersCacheTest {
    private val cache = TenantMembersCache(Clock.systemUTC())
    private val tenant = TenantId(UUID.randomUUID())
    private val other = TenantId(UUID.randomUUID())
    private var listings = 0
    private var roster = listOf(member("ana"))

    private fun member(subject: String) = DirectoryMember(subject, null, null, setOf(ANALYST_ROLE))
    private fun members(of: TenantId = tenant) = cache.members(of) { listings++; roster }

    @AfterEach
    fun endTransaction() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) TransactionSynchronizationManager.clearSynchronization()
    }

    /** Runs the registered synchronizations the way a transaction manager does when it completes with [status]. */
    private fun complete(status: Int) {
        val synchronizations = TransactionSynchronizationManager.getSynchronizations()
        TransactionSynchronizationManager.clearSynchronization()
        synchronizations.forEach { it.afterCompletion(status) }
    }

    @Test
    fun `a second listing of the same organization is served from the cache`() {
        members()
        members()

        assertThat(listings).isEqualTo(1)
    }

    @Test
    fun `each organization has its own entry`() {
        members()
        members(other)

        assertThat(listings).isEqualTo(2)
    }

    @Test
    fun `outside a transaction, eviction is immediate`() {
        members()
        cache.evict(tenant)
        roster = emptyList()

        assertThat(members()).isEmpty()
    }

    @Test
    fun `a change inside a transaction is evicted again after commit, so a listing during it is not kept`() {
        members()
        TransactionSynchronizationManager.initSynchronization()

        cache.evict(tenant)
        roster = emptyList() // the identity provider already changed; another request lists it before the commit
        members()
        complete(TransactionSynchronization.STATUS_COMMITTED)

        roster = listOf(member("rui"))
        assertThat(members().map { it.subject }).containsExactly("rui")
        assertThat(listings).isEqualTo(3)
    }

    @Test
    fun `a rolled back change is evicted too, after the compensation has run`() {
        TransactionSynchronizationManager.initSynchronization()
        cache.evict(tenant)
        members() // half-way state, e.g. the analyst already left in the identity provider
        complete(TransactionSynchronization.STATUS_ROLLED_BACK)

        members()
        assertThat(listings).isEqualTo(2)
    }

    @Test
    fun `eviction leaves other organizations cached`() {
        members()
        members(other)
        cache.evict(tenant)
        members(other)

        assertThat(listings).isEqualTo(2)
    }
}
