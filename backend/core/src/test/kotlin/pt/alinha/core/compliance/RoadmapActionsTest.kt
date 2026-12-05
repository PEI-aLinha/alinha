package pt.alinha.core.compliance

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * The core's own behaviour in this contract: the defaults of an implementation that only reads. `find`, the real
 * `isValidated` and their tenant isolation belong to the implementation, tested in the assessment plugin
 * (`RoadmapRiskRankingTest`).
 */
class RoadmapActionsTest {
    private val readOnly = object : RoadmapActions {
        override fun find(ids: Collection<UUID>) = emptyList<RoadmapActionRef>()
    }

    @Test
    fun `an implementation that only reads refuses to propose, unlike a tenant without a roadmap (null)`() {
        assertThrows(UnsupportedOperationException::class.java) {
            readOnly.addProposed("Isolar as cópias de segurança da rede")
        }
    }

    @Test
    fun `an implementation that only reads has no validated roadmap, so the register stays closed`() {
        assertFalse(readOnly.isValidated())
    }

    @Test
    fun `without a framework the default addProposed is used, so an older implementation keeps working`() {
        val ref = RoadmapActionRef(UUID.randomUUID(), UUID.randomUUID(), null)
        val defaultOnly = object : RoadmapActions {
            override fun find(ids: Collection<UUID>) = emptyList<RoadmapActionRef>()
            override fun addProposed(title: String) = ref
        }

        assertEquals(ref, defaultOnly.addProposed("Isolar as cópias de segurança da rede", null))
        assertThrows(UnsupportedOperationException::class.java) {
            defaultOnly.addProposed("Isolar as cópias de segurança da rede", "soc-cmm")
        }
    }
}
