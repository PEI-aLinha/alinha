package pt.alinha.core.access.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import pt.alinha.core.registry.PluginRegistry
import pt.alinha.pluginapi.AlinhaPlugin
import pt.alinha.pluginapi.PluginKind
import pt.alinha.pluginapi.PluginManifest

class RegistryCurrentPermissionsTest {
    private val plugin = object : AlinhaPlugin {
        override val manifest = PluginManifest(
            id = "risk", name = "risk", kind = PluginKind.FEATURE, version = "1.0.0",
            permissions = setOf("risk:read", "risk:edit"),
            rolePermissions = mapOf("consultant" to setOf("risk:read", "risk:edit"), "responsible" to setOf("risk:read")),
        )
    }
    private val permissions = RegistryCurrentPermissions(RolePermissionRegistry(PluginRegistry(listOf(plugin))))

    private fun signIn(role: String) {
        SecurityContextHolder.getContext().authentication = TestingAuthenticationToken("u", "n/a", ROLE_PREFIX + role)
    }

    @AfterEach
    fun signOut() = SecurityContextHolder.clearContext()

    @Test
    fun `answers from the current user's roles, as the endpoint check does`() {
        signIn("responsible")
        assertThat(permissions.has("risk", "read")).isTrue()
        assertThat(permissions.has("risk", "edit")).isFalse()

        signIn("consultant")
        assertThat(permissions.has("risk", "edit")).isTrue()
    }

    @Test
    fun `nobody signed in has no permission`() {
        assertThat(permissions.has("risk", "read")).isFalse()
    }
}
