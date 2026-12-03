package pt.alinha.core.tenant.internal

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import jakarta.persistence.EntityManager
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.orm.jpa.EntityManagerHolder
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import pt.alinha.pluginapi.TenantId
import java.util.UUID
import java.util.concurrent.Executors
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull

class JwtTenantContextTest {

    private val context = JwtTenantContext()
    private val requestTenant = TenantId(UUID.randomUUID())
    private val otherTenant = TenantId(UUID.randomUUID())

    @AfterEach
    fun clearRequest() {
        RequestContextHolder.resetRequestAttributes()
        SecurityContextHolder.clearContext()
    }

    private fun signIn(role: String, claims: Map<String, Any>) {
        val jwt = Jwt.withTokenValue("t").header("alg", "none").subject("user-1").claims { it.putAll(claims) }.build()
        SecurityContextHolder.getContext().authentication = JwtAuthenticationToken(jwt, listOf(SimpleGrantedAuthority("ROLE_$role")))
    }

    @Test
    fun `a consultant's assigned tenants are the token's tenants claim, malformed entries skipped`() {
        signIn("consultant", mapOf(ASSIGNED_TENANTS_CLAIM to listOf(requestTenant.value.toString(), "nope", otherTenant.value.toString())))

        assertEquals(setOf(requestTenant, otherTenant), context.assignedTenants())
    }

    @Test
    fun `a client user has no assigned tenants, even with a tenants claim`() {
        signIn("responsible", mapOf(TENANT_CLAIM to requestTenant.value.toString(), ASSIGNED_TENANTS_CLAIM to listOf(otherTenant.value.toString())))

        assertEquals(emptySet<TenantId>(), context.assignedTenants())
    }

    @Test
    fun `an assigned tenant can be bound inside a tenant-agnostic request, and only for the block`() {
        RequestContextHolder.setRequestAttributes(ServletRequestAttributes(MockHttpServletRequest()))
        signIn("consultant", mapOf(ASSIGNED_TENANTS_CLAIM to listOf(otherTenant.value.toString())))

        assertEquals(otherTenant, context.runAsAssignedTenant(otherTenant) { context.current() })
        assertNull(context.currentOrNull())
    }

    @Test
    fun `a tenant outside the token's claim cannot be bound as assigned`() {
        RequestContextHolder.setRequestAttributes(ServletRequestAttributes(MockHttpServletRequest()))
        signIn("consultant", mapOf(ASSIGNED_TENANTS_CLAIM to listOf(otherTenant.value.toString())))

        assertThrows<IllegalStateException> { context.runAsAssignedTenant(requestTenant) { } }
    }

    @Test
    fun `an assigned tenant cannot be bound outside a request`() {
        signIn("consultant", mapOf(ASSIGNED_TENANTS_CLAIM to listOf(otherTenant.value.toString())))

        assertThrows<IllegalStateException> { context.runAsAssignedTenant(otherTenant) { } }
        assertNull(context.currentOrNull())
    }

    @Test
    fun `an assigned tenant cannot be bound inside a tenant-scoped request`() {
        val request = MockHttpServletRequest().apply { setAttribute(TENANT_ATTRIBUTE, requestTenant) }
        RequestContextHolder.setRequestAttributes(ServletRequestAttributes(request))
        signIn("consultant", mapOf(ASSIGNED_TENANTS_CLAIM to listOf(otherTenant.value.toString())))

        assertThrows<IllegalStateException> { context.runAsAssignedTenant(otherTenant) { } }
        assertEquals(requestTenant, context.current())
    }

    @Test
    fun `without an authenticated token there are no assigned tenants`() {
        assertEquals(emptySet<TenantId>(), context.assignedTenants())
    }

    @Test
    fun `runAs is rejected inside a tenant-scoped request`() {
        val request = MockHttpServletRequest().apply { setAttribute(TENANT_ATTRIBUTE, requestTenant) }
        RequestContextHolder.setRequestAttributes(ServletRequestAttributes(request))

        assertThrows<IllegalStateException> { context.runAs(otherTenant) { } }
        assertEquals(requestTenant, context.current())
    }

    @Test
    fun `runAs is rejected inside a tenant-agnostic request`() {
        RequestContextHolder.setRequestAttributes(ServletRequestAttributes(MockHttpServletRequest()))

        assertThrows<IllegalStateException> { context.runAs(otherTenant) { } }
        assertNull(context.currentOrNull())
    }

    @Test
    fun `runAs sets the tenant outside a request and restores it afterwards`() {
        assertEquals(otherTenant, context.runAs(otherTenant) { context.current() })
        assertNull(context.currentOrNull())
    }

    @Test
    fun `a new tenant can be bound inside a tenant-agnostic request, and only for the block`() {
        RequestContextHolder.setRequestAttributes(ServletRequestAttributes(MockHttpServletRequest()))

        assertEquals(otherTenant, context.runAsNewTenant(otherTenant) { context.current() })
        assertNull(context.currentOrNull())
    }

    @Test
    fun `a new tenant cannot be bound while an open-in-view JPA session is bound to the thread`() {
        RequestContextHolder.setRequestAttributes(ServletRequestAttributes(MockHttpServletRequest()))
        val session = java.lang.reflect.Proxy.newProxyInstance(
            EntityManager::class.java.classLoader, arrayOf(EntityManager::class.java),
        ) { _, _, _ -> null } as EntityManager
        val key = Any()
        TransactionSynchronizationManager.bindResource(key, EntityManagerHolder(session))
        try {
            assertThrows<IllegalStateException> { context.runAsNewTenant(otherTenant) { } }
            assertNull(context.currentOrNull())
        } finally {
            TransactionSynchronizationManager.unbindResource(key)
        }
    }

    @Test
    fun `a new tenant cannot be bound inside a tenant-scoped request`() {
        val request = MockHttpServletRequest().apply { setAttribute(TENANT_ATTRIBUTE, requestTenant) }
        RequestContextHolder.setRequestAttributes(ServletRequestAttributes(request))

        assertThrows<IllegalStateException> { context.runAsNewTenant(otherTenant) { } }
        assertEquals(requestTenant, context.current())
    }

    @Test
    fun `a thread started from a request does not inherit the request tenant`() {
        val request = MockHttpServletRequest().apply { setAttribute(TENANT_ATTRIBUTE, requestTenant) }
        RequestContextHolder.setRequestAttributes(ServletRequestAttributes(request))

        val seenByAsyncWork = Executors.newSingleThreadExecutor().use { executor ->
            executor.submit<TenantId?> { context.currentOrNull() }.get()
        }

        assertNull(seenByAsyncWork)
        assertEquals(requestTenant, context.current())
    }
}
