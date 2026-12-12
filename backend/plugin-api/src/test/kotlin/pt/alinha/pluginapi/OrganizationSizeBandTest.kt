package pt.alinha.pluginapi

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class OrganizationSizeBandTest {
    @Test
    fun `headcount and turnover under the micro limits give micro`() {
        assertEquals(OrganizationSizeBand.MICRO, OrganizationSizeBand.of(9, 2_000_000))
    }

    @Test
    fun `the larger of headcount and turnover decides`() {
        assertEquals(OrganizationSizeBand.SMALL, OrganizationSizeBand.of(3, 2_000_001))
        assertEquals(OrganizationSizeBand.SMALL, OrganizationSizeBand.of(10, 100_000))
        assertEquals(OrganizationSizeBand.MEDIUM, OrganizationSizeBand.of(49, 10_000_001))
        assertEquals(OrganizationSizeBand.MEDIUM, OrganizationSizeBand.of(50, 1_000_000))
    }

    @Test
    fun `250 people or more than 50 million is large`() {
        assertEquals(OrganizationSizeBand.LARGE, OrganizationSizeBand.of(250, 1_000_000))
        assertEquals(OrganizationSizeBand.LARGE, OrganizationSizeBand.of(20, 50_000_001))
    }
}
