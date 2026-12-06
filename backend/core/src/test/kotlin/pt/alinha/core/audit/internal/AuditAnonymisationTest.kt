package pt.alinha.core.audit.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.dao.DataAccessException
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.sql.DriverManager
import java.sql.SQLException
import java.util.UUID

/**
 * alinha#74 (RNF15): `actor` is anonymised after one year, without breaking append-only (RNF04) for the application.
 * The application calls `audit.anonymise_actors`, a SECURITY DEFINER function owned by the role `alinha_audit_admin`;
 * that role may change nothing but `actor`, and the function refuses entries younger than a year.
 */
@SpringBootTest(
    classes = [AuditTestApplication::class],
    properties = ["alinha.audit.anonymisation.pepper=0123456789abcdef-test-pepper", "alinha.audit.anonymisation.batch-size=2"],
)
@Import(AuditAnonymiser::class)
class AuditAnonymisationTest {
    companion object {
        private val APP_PASSWORD = UUID.randomUUID().toString()
        private const val PEPPER = "0123456789abcdef-test-pepper"

        @DynamicPropertySource
        @JvmStatic
        fun datasource(registry: DynamicPropertyRegistry) = AuditDatabase.register(registry)
    }

    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var anonymiser: AuditAnonymiser

    private val tenant = UUID.randomUUID()

    @BeforeEach
    fun clean() {
        // The trigger refuses DELETE for everyone: start from a tenant of our own instead of an empty table.
    }

    private fun insert(actor: String, yearsAgo: Double, action: String = "x"): UUID {
        val id = UUID.randomUUID()
        jdbc.update(
            "insert into audit.audit_event (id, tenant_id, actor, action, entity_type, entity_id, occurred_at) " +
                "values (?, ?, ?, ?, 'fixture', 'e', now() - ? * interval '1 day')",
            id, tenant, actor, action, yearsAgo * 365,
        )
        return id
    }

    /** An entry about a person, as the core writes them: `tenant.member-removed` or `tenant.consultant_assigned`. */
    private fun insertAbout(actor: String, yearsAgo: Double, action: String, entityType: String, entityId: String, details: String?): UUID {
        val id = UUID.randomUUID()
        jdbc.update(
            "insert into audit.audit_event (id, tenant_id, actor, action, entity_type, entity_id, details, occurred_at) " +
                "values (?, ?, ?, ?, ?, ?, ?::jsonb, now() - ? * interval '1 day')",
            id, tenant, actor, action, entityType, entityId, details, yearsAgo * 365,
        )
        return id
    }

    private fun memberRemoved(subject: String, yearsAgo: Double, by: String = "user-officer") =
        insertAbout(by, yearsAgo, "tenant.member-removed", "member", subject, """{"role": "analyst"}""")

    private fun consultantAssigned(consultant: String, yearsAgo: Double, by: String = "system") = insertAbout(
        by, yearsAgo, "tenant.consultant_assigned", "tenant", tenant.toString(),
        """{"consultant": "$consultant", "alreadyInIdentityProvider": true}""",
    )

    private fun column(id: UUID, sql: String) = jdbc.queryForObject("select $sql from audit.audit_event where id = ?", String::class.java, id)!!

    private fun actorOf(id: UUID) = jdbc.queryForObject("select actor from audit.audit_event where id = ?", String::class.java, id)!!

    /** Runs [sql] as the audit admin role: SET ROLE on the owner's own connection, as only that role may. */
    private fun asAuditAdmin(sql: String) = jdbc.execute(
        ConnectionCallback { c ->
            c.createStatement().use { it.execute("set role alinha_audit_admin") }
            try {
                c.createStatement().use { it.execute(sql) }
            } finally {
                c.createStatement().use { it.execute("reset role") }
            }
        },
    )

    private fun asRuntimeRole(block: (java.sql.Connection) -> Unit) {
        jdbc.execute("alter role alinha_app login password '$APP_PASSWORD'")
        DriverManager.getConnection(AuditDatabase.postgres.jdbcUrl, "alinha_app", APP_PASSWORD).use(block)
    }

    // --- the role ---------------------------------------------------------------------------------------------

    @Test
    fun `the audit admin role may turn actor into a pseudonym and change nothing else`() {
        val id = insert("user-1", 2.0)
        val anon = "anon-" + "1".repeat(32)
        asAuditAdmin("update audit.audit_event set actor = '$anon' where id = '$id'")
        assertThat(actorOf(id)).isEqualTo(anon)

        listOf(
            // ADR 0013: actor may only become a pseudonym, never any other value.
            "actor = 'someone-else'", "actor = 'anon-x'", "actor = 'system'",
            "action = 'tampered'", "entity_type = 'other'", "entity_id = 'other'", "details = '{\"a\":1}'::jsonb",
            "occurred_at = now()", "tenant_id = gen_random_uuid()", "id = gen_random_uuid()",
        ).forEach { set ->
            val e = assertThrows<DataAccessException>(set) { asAuditAdmin("update audit.audit_event set $set where id = '$id'") }
            assertThat(e.mostSpecificCause.message).describedAs(set).containsAnyOf("append-only", "permission denied")
        }
    }

    @Test
    fun `the audit admin role cannot delete or truncate`() {
        insert("user-1", 2.0)
        listOf("delete from audit.audit_event", "truncate audit.audit_event").forEach { sql ->
            val e = assertThrows<DataAccessException>(sql) { asAuditAdmin(sql) }
            assertThat(e.mostSpecificCause.message).describedAs(sql).containsAnyOf("append-only", "permission denied")
        }
    }

    @Test
    fun `nobody else may update actor, not even the owner or the runtime role`() {
        val id = insert("user-1", 2.0)

        val owner = assertThrows<DataAccessException> { jdbc.update("update audit.audit_event set actor = 'anon-x' where id = ?", id) }
        assertThat(owner.mostSpecificCause.message).contains("append-only")
        asRuntimeRole { c ->
            val e = assertThrows<SQLException> { c.createStatement().use { it.execute("update audit.audit_event set actor = 'anon-x' where id = '$id'") } }
            assertThat(e.sqlState).isEqualTo("42501")
        }
        assertThat(actorOf(id)).isEqualTo("user-1")
    }

    // --- the function the application calls -------------------------------------------------------------------

    private fun anonymiseAsApp(olderThan: String = "now() - interval '1 year'", pepper: String = PEPPER): Int {
        var count = 0
        asRuntimeRole { c ->
            c.createStatement().use { s ->
                s.executeQuery("select audit.anonymise_actors($olderThan, '$pepper', 100)").use { rs ->
                    rs.next()
                    count = rs.getInt(1)
                }
            }
        }
        return count
    }

    @Test
    fun `the runtime role can anonymise old entries through the function, and only those`() {
        val old = insert("user-old-1", 2.0)
        val recent = insert("user-recent", 0.5)
        val system = insert("system", 3.0)

        assertThat(anonymiseAsApp()).isGreaterThanOrEqualTo(1)

        assertThat(actorOf(old)).startsWith("anon-").doesNotContain("user-old-1")
        assertThat(actorOf(recent)).isEqualTo("user-recent")
        assertThat(actorOf(system)).isEqualTo("system")
    }

    @Test
    fun `the pseudonym is stable for a person, differs between people and depends on the pepper`() {
        val a1 = insert("user-stable-a", 2.0)
        val a2 = insert("user-stable-a", 3.0)
        val b = insert("user-stable-b", 2.0)

        anonymiseAsApp()

        assertThat(actorOf(a1)).isEqualTo(actorOf(a2))
        assertThat(actorOf(a1)).isNotEqualTo(actorOf(b))
        val other = insert("user-stable-a", 2.0)
        // A different pepper gives a different pseudonym for the same sub: the pepper is what keeps it from being reversed.
        anonymiseAsApp(pepper = "another-pepper-0123456789")
        assertThat(actorOf(other)).isNotEqualTo(actorOf(a1))
    }

    @Test
    fun `an entry is anonymised once, and its action and details are untouched`() {
        val id = insert("user-once", 2.0, action = "assessment.answer")

        anonymiseAsApp()
        val first = actorOf(id)
        anonymiseAsApp()

        assertThat(actorOf(id)).isEqualTo(first)
        assertThat(jdbc.queryForObject("select action from audit.audit_event where id = ?", String::class.java, id)).isEqualTo("assessment.answer")
    }

    @Test
    fun `the function refuses to touch entries younger than a year, or to run without a real pepper`() {
        val recent = insert("user-recent-2", 0.9)

        assertThrows<SQLException> { anonymiseAsApp(olderThan = "now()") }
        assertThrows<SQLException> { anonymiseAsApp(olderThan = "now() - interval '364 days'") }
        assertThrows<SQLException> { anonymiseAsApp(pepper = "short") }

        assertThat(actorOf(recent)).isEqualTo("user-recent-2")
    }

    @Test
    fun `an actor that only looks like a pseudonym by its prefix is still anonymised`() {
        val id = insert("anon-someone", 2.0)

        anonymiseAsApp()

        assertThat(actorOf(id)).matches("anon-[0-9a-f]{32}")
    }

    @Test
    fun `the migration leaves no way into the audit admin role`() {
        val members = jdbc.queryForObject(
            "select count(*) from pg_auth_members m join pg_roles r on r.oid = m.roleid " +
                "join pg_roles u on u.oid = m.member where r.rolname = 'alinha_audit_admin' and not u.rolsuper",
            Int::class.java,
        )
        assertThat(members).isZero()
        assertThat(jdbc.queryForObject("select has_schema_privilege('alinha_audit_admin', 'audit', 'CREATE')", Boolean::class.java)).isFalse()
        asRuntimeRole { c ->
            assertThrows<SQLException> { c.createStatement().use { it.execute("set role alinha_audit_admin") } }
        }
    }

    @Test
    fun `the update guard compares every column but actor`() {
        // A new column must be added to audit.guard_update in a new migration, or the audit admin role could rewrite it.
        val columns = jdbc.queryForList(
            "select column_name from information_schema.columns where table_schema = 'audit' and table_name = 'audit_event'",
            String::class.java,
        )
        assertThat(columns).containsExactlyInAnyOrder(
            "id", "tenant_id", "actor", "action", "entity_type", "entity_id", "details", "occurred_at",
            "ai_model", "ai_prompt_version", "ai_sources", "ai_generated_at",
        )
    }

    // --- entries about a person (inessgomes on #307) ---------------------------------------------------------

    @Test
    fun `a removed member's sub in entity_id gets the same pseudonym as that person's actor`() {
        val removed = memberRemoved("user-removed-analyst", 2.0)
        val didSomething = insert("user-removed-analyst", 2.0)

        anonymiseAsApp()

        assertThat(column(removed, "entity_id")).matches("anon-[0-9a-f]{32}").isEqualTo(actorOf(didSomething))
        assertThat(column(removed, "entity_type")).isEqualTo("member")
        assertThat(column(removed, "details::text")).isEqualTo("""{"role": "analyst"}""")
    }

    @Test
    fun `an assigned consultant's sub in details gets the same pseudonym, and the rest of details stays`() {
        val assigned = consultantAssigned("user-consultant", 2.0)
        val didSomething = insert("user-consultant", 2.0)

        anonymiseAsApp()

        assertThat(column(assigned, "details ->> 'consultant'")).matches("anon-[0-9a-f]{32}").isEqualTo(actorOf(didSomething))
        assertThat(column(assigned, "details ->> 'alreadyInIdentityProvider'")).isEqualTo("true")
        assertThat(column(assigned, "entity_id")).isEqualTo(tenant.toString())
        // Written by the platform: the actor is not a person and stays.
        assertThat(actorOf(assigned)).isEqualTo("system")
    }

    @Test
    fun `entries about a person younger than a year keep the sub`() {
        val removed = memberRemoved("user-recent-member", 0.5)
        val assigned = consultantAssigned("user-recent-consultant", 0.5)

        anonymiseAsApp()

        assertThat(column(removed, "entity_id")).isEqualTo("user-recent-member")
        assertThat(column(assigned, "details ->> 'consultant'")).isEqualTo("user-recent-consultant")
    }

    @Test
    fun `the job reaches a person outside actor even when the actor is already done`() {
        val removed = memberRemoved("user-late-member", 2.0, by = "system")

        anonymiser.anonymiseOnce()

        assertThat(column(removed, "entity_id")).matches("anon-[0-9a-f]{32}")
    }

    @Test
    fun `the audit admin role may turn those subs into pseudonyms, and nothing more`() {
        val removed = memberRemoved("user-guard-member", 2.0)
        val assigned = consultantAssigned("user-guard-consultant", 2.0)
        val other = insert("user-guard-other", 2.0)
        val anon = "anon-" + "0".repeat(32)

        asAuditAdmin("update audit.audit_event set entity_id = '$anon' where id = '$removed'")
        asAuditAdmin("update audit.audit_event set details = jsonb_set(details, '{consultant}', '\"$anon\"') where id = '$assigned'")
        assertThat(column(removed, "entity_id")).isEqualTo(anon)
        assertThat(column(assigned, "details ->> 'consultant'")).isEqualTo(anon)

        listOf(
            "entity_id = 'someone-else' where id = '$removed'",
            "entity_id = '$anon' where id = '$other'",
            "details = jsonb_set(details, '{consultant}', '\"someone-else\"') where id = '$assigned'",
            "details = jsonb_set(details, '{alreadyInIdentityProvider}', 'false') where id = '$assigned'",
        ).forEach { set ->
            val e = assertThrows<DataAccessException>(set) { asAuditAdmin("update audit.audit_event set $set") }
            assertThat(e.mostSpecificCause.message).describedAs(set).contains("append-only")
        }
    }

    // --- the job ----------------------------------------------------------------------------------------------

    @Test
    fun `the job anonymises everything older than its age, in batches`() {
        val ids = (1..5).map { insert("user-job-$it", 2.0) }
        val recent = insert("user-job-recent", 0.1)

        assertThat(anonymiser.anonymiseOnce()).isGreaterThanOrEqualTo(5)

        assertThat(ids.map(::actorOf)).allMatch { it.startsWith("anon-") }
        assertThat(actorOf(recent)).isEqualTo("user-job-recent")
    }
}
