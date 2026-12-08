package pt.alinha.core.audit

/**
 * Whether a caller without `audit:read-all` (the client's Designated Officer) may read the history of one record
 * (`GET /api/audit/events?entityType=&entityId=`, #319). Only the plugin that owns a record knows whether the client
 * may see it (a risk only once the register is released, for example), so that plugin answers for its own entity
 * types, as one bean implementing this interface.
 *
 * Deny by default: a type no bean declares is refused, the core's own records included (tenant, members,
 * invitations, provider credentials, jobs). Two beans declaring the same type fail the startup.
 */
interface AuditVisibility {
    /** The audit trail's entity types this bean answers for: only types its own plugin records. */
    val entityTypes: Set<String>

    /**
     * True when the caller of the current request may read the history of this record.
     * Called only with one of [entityTypes], and only for callers without `audit:read-all`. The tenant needs no check
     * here: the history itself is read for the current tenant only ([AuditHistory]), so another organization's id
     * returns no entries whatever this answers.
     */
    fun canReadHistory(entityType: String, entityId: String): Boolean
}
