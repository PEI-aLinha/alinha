package pt.alinha.core.tenant

/**
 * How to reach the current organization's consultants: for the e-mails that tell them about it (notifications#3, #4),
 * and as the client's contact for urgent matters on its compliance dashboard (dashboard-reports#4,
 * `GET /api/dashboard-reports/summary`, permission `dashboard:read`). The consultants live in the identity provider,
 * which plugins never call; this is the one read they need.
 *
 * Personal data: the address is the consultant's work e-mail. Use it to queue an e-mail, or return it in that
 * dashboard response, and drop it. Never store it, log it or put it in an event (docs/events.md). Events carry the
 * consultant's `sub`; look it up here.
 */
interface ConsultantContacts {
    /**
     * The e-mail of every enabled consultant who has the current tenant ([TenantContext.current]; use `runAs` in an
     * event listener) in their `tenants`, by token `sub`. A consultant whose account has no e-mail is left out. Empty
     * when the organization has no consultant yet.
     *
     * Calls the identity provider (bounded at about 10 s); a failure there throws, so a listener's publication stays
     * incomplete instead of reading as "nobody to tell".
     */
    fun consultantEmails(): Map<String, String>
}
