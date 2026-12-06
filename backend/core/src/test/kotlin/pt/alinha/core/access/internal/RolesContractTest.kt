package pt.alinha.core.access.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import pt.alinha.core.contracts.ContractExamples
import pt.alinha.pluginapi.NavArea
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.readValue
import kotlin.io.path.readText

/** The core's side of contracts/access/roles.json; the shell tests the same file (alinha#112). */
class RolesContractTest {
    private val contract: Map<String, String> =
        @Suppress("UNCHECKED_CAST")
        (JsonMapper.builder().build()
            .readValue<Map<String, Any>>(ContractExamples.root.resolve("access/roles.json").readText())
            .getValue("roles") as Map<String, String>)

    /** `/portfolio` pages without an organization are part of the consultant's shell area (ADR 0006). */
    private fun NavArea.shellArea() = if (this == NavArea.PORTFOLIO) "consultant" else name.lowercase()

    @Test
    fun `knows exactly the roles of the contract`() {
        assertThat(Roles.KNOWN).containsExactlyInAnyOrderElementsOf(contract.keys)
    }

    @Test
    fun `each role opens the area the contract says`() {
        contract.forEach { (role, area) ->
            assertThat(Roles.areasFor(setOf(role))).describedAs(role).containsExactlyInAnyOrderElementsOf(NavArea.entries.filter { it.shellArea() == area })
        }
    }

    @Test
    fun `each area is opened by the roles the contract lists`() {
        NavArea.entries.forEach { area ->
            val expected = contract.filterValues { it == area.shellArea() }.keys
            assertThat(Roles.opening(area)).describedAs(area.name).containsExactlyInAnyOrderElementsOf(expected)
        }
    }
}
