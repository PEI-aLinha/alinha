package pt.alinha.core.tenant.internal

import org.springframework.stereotype.Component
import pt.alinha.core.tenant.ConsultantContact
import pt.alinha.core.tenant.ConsultantContacts
import pt.alinha.core.tenant.TenantContext

/** [ConsultantContacts] over the consultants group of the identity provider ([ConsultantIdentity]). */
@Component
class ConsultantContactsService(
    private val tenants: TenantContext,
    private val identity: ConsultantIdentity,
) : ConsultantContacts {

    override fun consultantEmails(): Map<String, String> =
        consultants().mapNotNull { consultant -> consultant.email?.let { consultant.subject to it } }.toMap()

    override fun consultants(): List<ConsultantContact> {
        val tenant = tenants.current()
        return identity.consultants()
            .filter { tenant in it.tenants }
            .map { ConsultantContact(it.subject, it.email, it.emergencyPhone) }
    }
}
