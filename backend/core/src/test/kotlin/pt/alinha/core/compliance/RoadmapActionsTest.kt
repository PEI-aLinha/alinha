package pt.alinha.core.compliance

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * The contract's value type and the shape callers rely on: unknown ids are absent, a proposed action has no control,
 * and the core's own default, `addProposed` of a read-only implementation, adds nothing (null). Tenant isolation of
 * the real implementation is tested in the assessment plugin (`RoadmapRiskRankingTest`, "the core contract finds
 * only the current organization's actions").
 */
class RoadmapActionsTest {
    private val roadmapId = UUID.randomUUID()
    private val fromControl = RoadmapActionRef(UUID.randomUUID(), roadmapId, "GV.OC-01")
    private val proposed = RoadmapActionRef(UUID.randomUUID(), roadmapId, controlId = null)

    private val actions = object : RoadmapActions {
        private val byId = listOf(fromControl, proposed).associateBy { it.id }
        override fun find(ids: Collection<UUID>) = ids.mapNotNull { byId[it] }
    }

    @Test
    fun `an unknown id is absent from the result`() {
        assertEquals(listOf(fromControl), actions.find(listOf(fromControl.id, UUID.randomUUID())))
    }

    @Test
    fun `a proposed action keeps its roadmap but has no control`() {
        val found = actions.find(setOf(proposed.id)).single()
        assertEquals(roadmapId, found.roadmapId)
        assertNull(found.controlId)
        assertEquals(proposed, found.copy())
    }

    @Test
    fun `an implementation that only reads proposes nothing`() {
        assertNull(actions.addProposed("Isolar as cópias de segurança da rede"))
    }
}
