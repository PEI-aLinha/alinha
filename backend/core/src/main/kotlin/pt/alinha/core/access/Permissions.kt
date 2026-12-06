package pt.alinha.core.access

import org.springframework.security.access.AccessDeniedException

/**
 * The permissions of the caller of the current request, for a rule [RequiresPermission] cannot express: one that
 * depends on the request's content. Example: saving a risk needs `risk:edit`, and also `roadmap:edit` when it adds
 * actions to the roadmap.
 */
interface Permissions {
    /** True when the caller of the current request holds `resource:action`. */
    fun has(resource: String, action: String): Boolean

    /** Refuses the request with 403, like a missing [RequiresPermission], unless the caller holds `resource:action`. */
    fun require(resource: String, action: String) {
        if (!has(resource, action)) throw AccessDeniedException("Missing permission $resource:$action")
    }
}
