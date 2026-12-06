package pt.alinha.core.compliance

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.util.UUID

/** The contract's value type: callers compare refs by value (a link is kept when the same ref comes back). */
class RoadmapActionRefTest {
    private val roadmapId = UUID.randomUUID()
    private val actionId = UUID.randomUUID()

    @Test
    fun `two refs to the same action of the same roadmap are equal`() {
        val ref = RoadmapActionRef(actionId, roadmapId, "GV.OC-01")
        assertEquals(RoadmapActionRef(actionId, roadmapId, "GV.OC-01"), ref)
        assertEquals(ref.hashCode(), RoadmapActionRef(actionId, roadmapId, "GV.OC-01").hashCode())
    }

    @Test
    fun `a proposed action has a roadmap but no control`() {
        val proposed = RoadmapActionRef(actionId, roadmapId, controlId = null)
        assertEquals(actionId, proposed.id)
        assertEquals(roadmapId, proposed.roadmapId)
        assertNull(proposed.controlId)
        assertNotEquals(RoadmapActionRef(actionId, roadmapId, "GV.OC-01"), proposed)
    }
}
