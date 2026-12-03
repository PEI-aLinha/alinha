package pt.alinha.core.identity.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import pt.alinha.core.audit.internal.AuditDatabase
import pt.alinha.core.audit.internal.AuditTestApplication
import pt.alinha.pluginapi.TenantId
import java.util.UUID
import kotlin.random.Random

private const val TOKEN_HASH_BYTES = 32

/** Who has a recorded relation with an organization, on the real core schema. */
@SpringBootTest(classes = [AuditTestApplication::class], webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(JdbcTenantRelations::class)
class JdbcTenantRelationsIntegrationTest {
    companion object {
        @DynamicPropertySource
        @JvmStatic
        fun datasource(registry: DynamicPropertyRegistry) = AuditDatabase.register(registry)
    }

    @Autowired private lateinit var relations: TenantRelations
    @Autowired private lateinit var jdbc: JdbcTemplate

    private var tenant = TenantId(UUID.randomUUID())
    private var other = TenantId(UUID.randomUUID())
    private fun sub() = UUID.randomUUID().toString()

    @BeforeEach
    fun organizations() {
        tenant = organization(sub())
        other = organization(sub())
    }

    private fun organization(owner: String): TenantId {
        val id = UUID.randomUUID()
        jdbc.update("insert into core.tenant (id, owner_subject) values (?, ?)", id, owner)
        return TenantId(id)
    }

    private fun audit(tenant: TenantId, actor: String) = jdbc.update(
        "insert into audit.audit_event (id, tenant_id, actor, action, entity_type, entity_id) values (?, ?, ?, 'x.done', 'x', '1')",
        UUID.randomUUID(), tenant.value, actor,
    )

    @Test
    fun `actors of the organization's audit trail are related`() {
        val actor = sub()
        audit(tenant, actor)

        assertThat(relations.related(tenant, setOf(actor))).containsExactly(actor)
    }

    @Test
    fun `the owner and the assigned consultant are related`() {
        val owner = sub()
        val consultant = sub()
        val owned = organization(owner)
        jdbc.update("insert into core.consultant_assignment (tenant_id, consultant_subject) values (?, ?)", owned.value, consultant)

        assertThat(relations.related(owned, setOf(owner, consultant))).containsExactlyInAnyOrder(owner, consultant)
    }

    @Test
    fun `whoever invited or accepted an invitation, even one who left, is related`() {
        val inviter = sub()
        val analyst = sub()
        jdbc.update(
            """insert into core.invitation (id, tenant_id, email, role, token_hash, invited_by, created_at, expires_at,
               accepted_at, accepted_by, left_at) values (?, ?, 'a@empresa.pt', 'analyst', ?, ?, now(), now(), now(), ?, now())""",
            UUID.randomUUID(), tenant.value, ByteArray(TOKEN_HASH_BYTES).also { Random.nextBytes(it) },
            inviter, analyst,
        )

        assertThat(relations.related(tenant, setOf(inviter, analyst))).containsExactlyInAnyOrder(inviter, analyst)
    }

    @Test
    fun `people of another organization are not related`() {
        val stranger = sub()
        audit(other, stranger)

        assertThat(relations.related(tenant, setOf(stranger))).isEmpty()
    }

    @Test
    fun `nothing asked, nothing read`() {
        assertThat(relations.related(tenant, emptySet())).isEmpty()
    }
}
