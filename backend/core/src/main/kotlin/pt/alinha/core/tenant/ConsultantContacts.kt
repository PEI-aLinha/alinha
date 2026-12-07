package pt.alinha.core.tenant

/**
 * How to reach one of the current organization's consultants: their token `sub`, e-mail and emergency phone (FR34),
 * each contact null when the account has none. [toString] masks both, so a log line never carries them.
 */
data class ConsultantContact(val subject: String, val email: String?, val emergencyPhone: String?) {
    override fun toString(): String =
        "ConsultantContact(subject=$subject, email=${email?.let { "***" }}, emergencyPhone=${emergencyPhone?.let { "***" }})"
}

/**
 * How to reach the current organization's consultants, for the e-mails that tell them about it (notifications#3,
 * #4), the alerts that give the client their emergency contact (notifications#5, FR34), and as the client's contact
 * for urgent matters on its compliance dashboard (dashboard-reports#4, `GET /api/dashboard-reports/summary`,
 * permission `dashboard:read`). The consultants live in the identity provider, which plugins never call; this is the
 * one read they need.
 *
 * Personal data: use an address or a phone to queue an e-mail, or return the e-mail in that dashboard response, and
 * drop it. Never store it (beyond the e-mail itself, which the delivery log keeps as sent), log it or put it in an
 * event (docs/events.md). Events carry the consultant's `sub`; look it up here.
 */
interface ConsultantContacts {
    /**
     * The e-mail of every enabled consultant who has the current tenant ([TenantContext.current]; use `runAs` in an
     * event listener) in their `tenants`, by token `sub`. A consultant whose account has no e-mail is left out. Empty
     * when the organization has no consultant yet.
     *
     * Calls the identity provider (bounded at about 10 s), cached per tenant for a short time, so a screen or the legal
     * assistant can ask it on demand. A failure there throws, so a listener's publication stays incomplete instead of
     * reading as "nobody to tell".
     */
    fun consultantEmails(): Map<String, String>

    /**
     * Every enabled consultant of the current tenant, as [consultantEmails] but with consultants who have no e-mail
     * too, and each one's emergency phone: the account attribute `emergency_phone`, set by an administrator
     * (deploy/DEPLOYMENT.md), null when missing or not a phone number. Same identity provider call and failures.
     *
     * The default has no phones, so a test fake that only knows e-mails keeps working.
     */
    fun consultants(): List<ConsultantContact> =
        consultantEmails().map { (subject, email) -> ConsultantContact(subject, email, emergencyPhone = null) }
}
