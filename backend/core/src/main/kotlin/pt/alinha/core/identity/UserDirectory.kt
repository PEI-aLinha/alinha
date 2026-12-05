package pt.alinha.core.identity

/** What a [DisplayName] stands for, so a screen can show the fallbacks differently from a person's name. */
enum class DisplayNameKind {
    /** A person's name, or "Utilizador sem nome" when their account has none. */
    PERSON,

    /** "Sistema": jobs and event listeners (the audit trail's `system` actor). */
    SYSTEM,

    /** "Utilizador removido": a deleted account, or one with no relation to the current organization. */
    REMOVED,
}

/** How a person is shown in the interface. [name] is in Portuguese and is never an id. */
data class DisplayName(val name: String, val kind: DisplayNameKind)

/**
 * People's names for the token `sub`s that the platform stores (audit actors, risk owners, task assignees,
 * consultants), so no screen shows a raw id (#204). Names live in the identity provider only; plugins never call it.
 *
 * Only people related to the current organization ([pt.alinha.core.tenant.TenantContext.current]) are named: its
 * members, its consultants, and whoever is recorded in its data (its audit trail, its owner, its invitations). Any
 * other subject is answered as removed, exactly like a deleted account, so a caller cannot learn the name or the
 * existence of someone from another organization.
 */
interface UserDirectory {
    /**
     * One entry for each distinct subject in [subjects]: `system` is "Sistema"; a deleted, unknown or unrelated
     * subject is "Utilizador removido". Names are cached for a short time.
     *
     * @throws IllegalArgumentException with more than [MAX_SUBJECTS] subjects.
     * @throws org.springframework.web.ErrorResponseException 503 `IDENTITY_UNAVAILABLE` with `Retry-After` when the
     *   identity provider fails; render `e.body` with `e.headers` and `e.statusCode`, or fall back to a generic label.
     */
    fun names(subjects: Collection<String>): Map<String, DisplayName>

    companion object {
        /** Most subjects one call may ask for: a page of a list, not the whole organization's history. */
        const val MAX_SUBJECTS = 100

        /**
         * The audit trail's actor for jobs and event listeners. Reserved: no token may carry it as `sub` (#79), so it
         * always means the platform, never a person.
         */
        const val SYSTEM_SUBJECT = "system"
    }
}
