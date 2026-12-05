package pt.alinha.core.access.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import pt.alinha.pluginapi.NavArea

class RolesTest {
    @Test
    fun `a consultant opens the consultant and portfolio areas, nobody else the portfolio`() {
        assertThat(Roles.areasFor(setOf("consultant"))).containsExactlyInAnyOrder(NavArea.CONSULTANT, NavArea.PORTFOLIO)
        assertThat(Roles.opening(NavArea.PORTFOLIO)).containsExactly("consultant")
        assertThat(Roles.areasFor(setOf("responsible", "analyst"))).containsExactly(NavArea.CLIENT)
        assertThat(Roles.opening(NavArea.CLIENT)).containsExactlyInAnyOrder("responsible", "analyst")
    }

    @Test
    fun `unknown roles open nothing`() {
        assertThat(Roles.areasFor(setOf("visitor"))).isEmpty()
    }
}
