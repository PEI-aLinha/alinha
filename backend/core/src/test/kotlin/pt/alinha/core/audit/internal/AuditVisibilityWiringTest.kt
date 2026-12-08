package pt.alinha.core.audit.internal

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import pt.alinha.core.audit.AuditVisibility

class AuditVisibilityWiringTest {
    private fun visibility(vararg types: String) = object : AuditVisibility {
        override val entityTypes = types.toSet()
        override fun canReadHistory(entityType: String, entityId: String) = true
    }

    @Test
    fun `each declared type goes to the bean that declares it`() {
        val risks = visibility("risk", "asset")
        val orgs = visibility("organization")

        val byType = visibilityByType(listOf(risks, orgs))

        assertThat(byType).containsOnlyKeys("risk", "asset", "organization")
        assertThat(byType["asset"]).isSameAs(risks)
        assertThat(byType["organization"]).isSameAs(orgs)
    }

    @Test
    fun `without any bean no type is declared, so every record is refused to a client`() {
        assertThat(visibilityByType(emptyList())).isEmpty()
    }

    @Test
    fun `two beans declaring the same type fail the startup`() {
        assertThatThrownBy { visibilityByType(listOf(visibility("risk"), visibility("risk", "asset"))) }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("'risk'")
    }
}
