package pt.alinha.core.tenant.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import org.springframework.mock.web.MockHttpServletRequest
import pt.alinha.core.audit.internal.AuditDatabase
import pt.alinha.core.audit.internal.AuditTestApplication
import pt.alinha.core.tenant.TenantContext
import pt.alinha.core.tenant.TenantJobs
import pt.alinha.pluginapi.TenantId
import java.util.UUID

/** Scheduled work over every organization of `core.tenant`, on the real core schema. */
@SpringBootTest(classes = [AuditTestApplication::class], webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(TenantJobRunner::class)
class TenantJobRunnerIntegrationTest {
    companion object {
        @DynamicPropertySource
        @JvmStatic
        fun datasource(registry: DynamicPropertyRegistry) = AuditDatabase.register(registry)
    }

    @Autowired private lateinit var jobs: TenantJobs
    @Autowired private lateinit var tenants: TenantContext
    @Autowired private lateinit var tx: TransactionTemplate
    @Autowired private lateinit var jdbc: JdbcTemplate

    private fun newTenant(): TenantId {
        val tenant = TenantId(UUID.randomUUID())
        jdbc.update("insert into core.tenant (id, owner_subject) values (?, ?)", tenant.value, "test:" + tenant.value)
        return tenant
    }

    @Test
    fun `runs the block once per organization, as that organization`() {
        // Arrange: the database is shared with other test classes, so only these two are checked
        val first = newTenant()
        val second = newTenant()
        val seen = mutableListOf<Pair<TenantId, TenantId>>()

        // Act
        val failed = jobs.forEachTenant { tenant -> seen += tenant to tenants.current() }

        // Assert
        assertThat(failed).isEmpty()
        assertThat(seen).allSatisfy { (given, current) -> assertThat(current).isEqualTo(given) }
        assertThat(seen.map { it.first }).contains(first, second).doesNotHaveDuplicates()
    }

    @Test
    fun `a failing organization is reported and the others still run`() {
        val broken = newTenant()
        val fine = newTenant()
        val seen = mutableListOf<TenantId>()

        val failed = jobs.forEachTenant { tenant ->
            if (tenant == broken) error("boom")
            seen += tenant
        }

        assertThat(failed).containsExactly(broken)
        assertThat(seen).contains(fine).doesNotContain(broken)
        assertThrows<IllegalStateException> { tenants.current() }
    }

    @Test
    fun `a checked exception from Kotlin is a failure like any other, and no tenant is left bound`() {
        val broken = newTenant()
        val fine = newTenant()
        val seen = mutableListOf<TenantId>()

        val failed = jobs.forEachTenant { tenant ->
            if (tenant == broken) throw java.io.IOException("disk")
            seen += tenant
        }

        assertThat(failed).containsExactly(broken)
        assertThat(seen).contains(fine)
        assertThrows<IllegalStateException> { tenants.current() }
    }

    @Test
    fun `an Error is not caught, so it ends the run, and no tenant is left bound`() {
        newTenant()

        assertThrows<OutOfMemoryError> { jobs.forEachTenant { throw OutOfMemoryError("test") } }
        assertThrows<IllegalStateException> { tenants.current() }
    }

    @Test
    fun `no tenant is left bound after the run`() {
        newTenant()

        jobs.forEachTenant { }

        assertThrows<IllegalStateException> { tenants.current() }
    }

    @Test
    fun `is refused inside a transaction`() {
        newTenant()

        assertThrows<IllegalStateException> { tx.executeWithoutResult { jobs.forEachTenant { } } }
    }

    @Test
    fun `is refused inside an HTTP request`() {
        newTenant()
        RequestContextHolder.setRequestAttributes(ServletRequestAttributes(MockHttpServletRequest()))
        try {
            assertThrows<IllegalStateException> { jobs.forEachTenant { } }
        } finally {
            RequestContextHolder.resetRequestAttributes()
        }
    }
}
