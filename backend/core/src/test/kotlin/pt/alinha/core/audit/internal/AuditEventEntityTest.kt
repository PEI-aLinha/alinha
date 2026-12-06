package pt.alinha.core.audit.internal

import jakarta.persistence.EntityManager
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pt.alinha.core.audit.AiProvenance
import java.lang.reflect.Proxy
import java.time.Instant

/** The entity's view of itself and the trail's argument checks, without a database (the integration tests have one). */
class AuditEventEntityTest {

    private val at = Instant.parse("2026-12-05T10:00:00Z")

    @Test
    fun `an entry without AI content has no provenance`() {
        val entry = AuditEventEntity(actor = "rui", action = "risk.updated", entityType = "risk", entityId = "r1",
            details = mapOf("field" to "level"), occurredAt = at).toEntry()

        assertThat(entry.actor).isEqualTo("rui")
        assertThat(entry.action).isEqualTo("risk.updated")
        assertThat(entry.entityType).isEqualTo("risk")
        assertThat(entry.entityId).isEqualTo("r1")
        assertThat(entry.details).containsEntry("field", "level")
        assertThat(entry.provenance).isNull()
        assertThat(entry.occurredAt).isEqualTo(at)
    }

    @Test
    fun `an entry with AI content carries its provenance (RNF14)`() {
        val entry = AuditEventEntity(actor = "system", action = "roadmap.drafted", entityType = "roadmap", entityId = "a1",
            aiModel = "mistral-small", aiPromptVersion = "v2", aiSources = listOf("nis2/PR.GA-3"), aiGeneratedAt = at).toEntry()

        assertThat(entry.provenance).isEqualTo(AiProvenance("mistral-small", "v2", listOf("nis2/PR.GA-3"), at))
    }

    @Test
    fun `the trail refuses an entry without action, entity type or entity id before touching the database`() {
        val untouched = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(EntityManager::class.java)) { _, method, _ ->
            error("EntityManager.${method.name} must not be called")
        } as EntityManager
        val trail = JpaAuditTrail(untouched, AuditActor())

        assertThrows<IllegalArgumentException> { trail.record(" ", "risk", "r1", emptyMap(), null) }
        assertThrows<IllegalArgumentException> { trail.record("risk.updated", "", "r1", emptyMap(), null) }
        assertThrows<IllegalArgumentException> { trail.record("risk.updated", "risk", " ", emptyMap(), null) }
    }
}
