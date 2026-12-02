package pt.alinha.core.access.internal

import org.springframework.stereotype.Component
import pt.alinha.core.access.CurrentPermissions

/** [CurrentPermissions] from the same role-to-permission map as [RequiresPermissionInterceptor]. */
@Component
class RegistryCurrentPermissions(private val registry: RolePermissionRegistry) : CurrentPermissions {
    override fun has(resource: String, action: String): Boolean = "$resource:$action" in registry.permissionsOfCurrentUser()
}
