package pt.alinha.core.identity.internal

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import pt.alinha.pluginapi.TenantId

/**
 * The organization's owner, its assigned consultant, whoever invited or joined by invitation (removed analysts
 * included) and every actor of its audit trail. Plain SQL, outside Hibernate's tenant filter, so every branch filters
 * by the tenant itself.
 */
@Component
class JdbcTenantRelations(private val jdbc: JdbcClient) : TenantRelations {
    override fun related(tenant: TenantId, subjects: Set<String>): Set<String> {
        if (subjects.isEmpty()) return emptySet()
        return jdbc.sql(
            """
            select owner_subject from core.tenant where id = :tenant and owner_subject = any(:subjects)
            union
            select consultant_subject from core.consultant_assignment
             where tenant_id = :tenant and consultant_subject = any(:subjects)
            union
            select invited_by from core.invitation where tenant_id = :tenant and invited_by = any(:subjects)
            union
            select accepted_by from core.invitation where tenant_id = :tenant and accepted_by = any(:subjects)
            union
            select actor from audit.audit_event where tenant_id = :tenant and actor = any(:subjects)
            """.trimIndent(),
        )
            .param("tenant", tenant.value)
            .param("subjects", subjects.toTypedArray())
            .query(String::class.java)
            .list().filterNotNull().toSet()
    }
}
