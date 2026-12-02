package pt.alinha

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * Saving a risk with `proposedActions` writes to the roadmap while the endpoint only checks `risk:edit`
 * (docs/rbac.md). That holds only while every role with `risk:edit` also has `roadmap:edit`.
 */
class RiskRoadmapPermissionTest {

    private val grants = pluginManifests().flatMap { it.rolePermissions.entries }
        .groupBy({ it.key }, { it.value })
        .mapValues { (_, permissions) -> permissions.flatten().toSet() }

    @Test
    fun `every role that may edit risks may also edit the roadmap`() {
        val riskEditors = grants.filterValues { "risk:edit" in it }

        assertThat(riskEditors).describedAs("roles with risk:edit").isNotEmpty()
        assertThat(riskEditors.filterValues { "roadmap:edit" !in it }.keys)
            .describedAs("roles with risk:edit but without roadmap:edit")
            .isEmpty()
    }
}
