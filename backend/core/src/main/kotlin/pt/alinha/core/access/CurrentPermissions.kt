package pt.alinha.core.access

/**
 * The current user's permissions, for the few rules that depend on who reads rather than on the endpoint: for example
 * Risk & Assets shows the register to the Designated Officer only once the roadmap is validated, while the consultant
 * reads it while drafting (alinha#240). Endpoints still declare [RequiresPermission]; this never replaces it.
 */
interface CurrentPermissions {
    /** Whether the current user's roles grant `resource:action` in the current request. */
    fun has(resource: String, action: String): Boolean
}
