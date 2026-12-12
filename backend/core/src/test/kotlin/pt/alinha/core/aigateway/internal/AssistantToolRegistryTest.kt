package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import pt.alinha.core.access.Permissions
import pt.alinha.core.aigateway.AssistantCaller
import pt.alinha.core.aigateway.AssistantParamSpec
import pt.alinha.core.aigateway.AssistantParamType
import pt.alinha.core.aigateway.AssistantPermissionSpec
import pt.alinha.core.aigateway.AssistantTool
import pt.alinha.core.aigateway.AssistantToolResult
import pt.alinha.core.aigateway.AssistantToolSpec
import pt.alinha.pluginapi.TenantId
import java.util.UUID

/** ADR 0023: which tool beans the core accepts, and which it offers to a caller. */
class AssistantToolRegistryTest {
    private val permission = AssistantPermissionSpec("asset", "read")
    private val good = AssistantToolSpec("list_assets", "Ativos", "Lists assets.", permission)
    private val param = AssistantParamSpec("query", AssistantParamType.STRING, maxLength = 20, description = "Words")

    private fun tool(spec: () -> AssistantToolSpec) = object : AssistantTool {
        override val spec get() = spec()
        override fun call(caller: AssistantCaller, args: Map<String, Any?>): AssistantToolResult? = null
    }

    private fun tool(spec: AssistantToolSpec) = tool { spec }

    private fun caller(allowed: Boolean = true) = AssistantCaller(
        TenantId(UUID.randomUUID()),
        object : Permissions {
            override fun has(resource: String, action: String) = allowed
        },
    )

    private fun names(vararg specs: AssistantToolSpec) =
        AssistantToolRegistry(specs.map(::tool)).offered(caller()).map { it.spec.name }

    @Test
    fun `a spec that breaks a rule is skipped, the others stay`() {
        val bad = listOf(
            good.copy(name = "List"),
            good.copy(name = "1list"),
            good.copy(name = "list-assets"),
            good.copy(name = "a".repeat(65)),
            good.copy(name = "b", label = " "),
            good.copy(name = "c", label = "x".repeat(121)),
            good.copy(name = "c2", progress = " "),
            good.copy(name = "c3", progress = "x".repeat(121)),
            good.copy(name = "d", description = ""),
            good.copy(name = "e", description = "x".repeat(501)),
            good.copy(name = "f", permission = AssistantPermissionSpec("", "read")),
            good.copy(name = "g", params = listOf(param.copy(personal = true))),
            good.copy(name = "h", params = listOf(AssistantParamSpec("kind", AssistantParamType.ENUM))),
            good.copy(name = "i", params = listOf(param, param)),
            good.copy(name = "j", params = listOf(param.copy(name = ""))),
            good.copy(name = "k", params = (1..13).map { param.copy(name = "p$it") }),
        )

        assertThat(names(*(bad + good.copy(name = "a".repeat(64)) + good).toTypedArray()))
            .containsExactly("a".repeat(64), "list_assets")
    }

    @Test
    fun `a name already taken and a spec that throws are skipped`() {
        val registry = AssistantToolRegistry(
            listOf(tool(good), tool(good.copy(label = "Outro")), tool { error("boom") }),
        )

        assertThat(registry.offered(caller()).map { it.spec.label }).containsExactly("Ativos")
    }

    @Test
    fun `only tools the caller has the permission for are offered, at most the maximum`() {
        val registry = AssistantToolRegistry((1..AssistantToolRegistry.MAX_TOOLS + 6).map { tool(good.copy(name = "tool_${"%02d".format(it)}")) })

        assertThat(registry.offered(caller())).hasSize(AssistantToolRegistry.MAX_TOOLS)
        assertThat(registry.offered(caller(allowed = false))).isEmpty()
    }

    @Test
    fun `a cited tool section gets the tool's label, numbered or not`() {
        val registry = AssistantToolRegistry(listOf(tool(good)))

        assertThat(registry.labelOf("org:list-assets")).isEqualTo("Ativos")
        assertThat(registry.labelOf("org:list-assets-2")).isEqualTo("Ativos")
        assertThat(registry.labelOf("org:other")).isNull()
    }
}
