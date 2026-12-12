package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pt.alinha.core.aigateway.AiRequest
import pt.alinha.core.aigateway.AiTask
import pt.alinha.core.aigateway.ClientData
import pt.alinha.core.aigateway.ClientDataKind.DOCUMENT
import pt.alinha.core.aigateway.ClientDataKind.PROFILE
import pt.alinha.core.compliance.Catalogue
import pt.alinha.core.compliance.Control
import pt.alinha.core.compliance.ControlStatus
import pt.alinha.core.compliance.ControlStatus.COMPLIANT
import pt.alinha.core.compliance.ControlStatus.GAP
import pt.alinha.core.compliance.ControlStatus.PARTIAL
import pt.alinha.core.compliance.Requirement
import pt.alinha.core.tenant.TenantContext
import pt.alinha.pluginapi.DomainEvent
import pt.alinha.pluginapi.TenantId
import java.util.UUID

class AiContextBuilderTest {
    private val tenantA = TenantId(UUID.randomUUID())
    private val tenantB = TenantId(UUID.randomUUID())
    private val builder = AiContextBuilder(FixedTenant(tenantA))

    private val catalogue = Catalogue(
        framework = "nis2-qnrcs",
        version = 1,
        title = "NIS2",
        sources = listOf("Decreto-Lei n.º 125/2025"),
        requirements = listOf(
            Requirement("R-1", "Ref R-1", "Texto R-1", controls = listOf("C-2")),
            Requirement("R-2", "Ref R-2", "Texto R-2", controls = listOf("C-1", "C-3")),
        ),
        controls = listOf("C-1", "C-2", "C-3").map { Control(it, "Título $it", BASIC, false, emptyList(), emptyList()) },
    )

    private fun request(
        statuses: Map<String, ControlStatus> = mapOf("C-1" to COMPLIANT, "C-2" to GAP),
        clientData: List<ClientData> = emptyList(),
    ) = AiRequest(
        task = AiTask.ROADMAP,
        catalogue = catalogue,
        evaluation = evaluationOf(statuses),
        clientData = clientData,
    )

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `actions are the gaps as {id, title, status, level, reference}, as contracts-ai asks for`() {
        val ctx = builder.build(request(statuses = mapOf("C-1" to COMPLIANT, "C-2" to GAP, "C-3" to PARTIAL)))

        val actions = ctx["actions"] as List<Map<String, Any?>>
        assertThat(actions.map { it["id"] }).containsExactly("C-2", "C-3")
        assertThat(actions[0]).isEqualTo(
            mapOf("id" to "C-2", "title" to "Título C-2", "status" to "gap", "level" to "basic", "reference" to "Ref R-1"),
        )
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `gaps hold only partial and gap controls, with title, level, status and requirement references`() {
        val ctx = builder.build(request(statuses = mapOf("C-1" to COMPLIANT, "C-2" to GAP, "C-3" to PARTIAL)))

        val gaps = ctx["gaps"] as List<Map<String, Any?>>
        assertThat(gaps.map { it["controlId"] }).containsExactly("C-2", "C-3")
        assertThat(gaps[0])
            .containsEntry("status", "gap")
            .containsEntry("level", "basic")
            .containsEntry("title", "Título C-2")
        assertThat(gaps[0]["requirements"]).isEqualTo(listOf(mapOf("reference" to "Ref R-1", "text" to "Texto R-1")))
        assertThat(gaps[1]).containsEntry("status", "partial")
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `gaps and actions are ordered by level, then catalogue order`() {
        val levels = mapOf("high-1" to "high", "basic-1" to BASIC, "substantial-1" to "substantial", "basic-2" to BASIC)
        val leveled = catalogue.copy(
            requirements = emptyList(),
            controls = levels.map { (id, level) -> Control(id, "Título $id", level, false, emptyList(), emptyList()) },
        )
        val ctx = builder.build(
            AiRequest(
                task = AiTask.ROADMAP,
                catalogue = leveled,
                evaluation = evaluationOf(levels.keys.associateWith { GAP }),
            ),
        )

        val expected = listOf("basic-1", "basic-2", "substantial-1", "high-1")
        assertThat((ctx["actions"] as List<Map<String, Any?>>).map { it["id"] }).containsExactlyElementsOf(expected)
        assertThat((ctx["gaps"] as List<Map<String, Any?>>).map { it["controlId"] }).containsExactlyElementsOf(expected)
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `a control with an off-scale level is ordered last`() {
        val levels = mapOf("odd-1" to "unknown", "high-1" to "high", "basic-1" to BASIC)
        val leveled = catalogue.copy(
            requirements = emptyList(),
            controls = levels.map { (id, level) -> Control(id, "Título $id", level, false, emptyList(), emptyList()) },
        )
        val ctx = builder.build(
            AiRequest(task = AiTask.ROADMAP, catalogue = leveled, evaluation = evaluationOf(levels.keys.associateWith { GAP })),
        )

        assertThat((ctx["actions"] as List<Map<String, Any?>>).map { it["id"] })
            .containsExactly("basic-1", "high-1", "odd-1")
    }

    @Test
    fun `assessment holds framework, catalogue version, engine version, levels and coverage`() {
        assertThat(builder.build(request())["assessment"]).isEqualTo(
            mapOf(
                "framework" to "nis2-qnrcs",
                "catalogueVersion" to 1,
                "engineVersion" to "rules.v1",
                "currentLevel" to null,
                "targetLevel" to "basic",
                "coverage" to 0.5,
            ),
        )
    }

    @Test
    fun `client data goes only under untrusted, grouped by kind`() {
        val ctx = builder.build(request(clientData = listOf(ClientData(tenantA, DOCUMENT, mapOf("body" to "x")))))

        assertThat(ctx.keys).containsExactly("assessment", "gaps", "actions", "untrusted")
        assertThat(ctx["untrusted"]).isEqualTo(mapOf("documents" to listOf(mapOf("body" to "x"))))
    }

    @Test
    fun `without client data untrusted is empty`() {
        assertThat(builder.build(request())["untrusted"]).isEqualTo(emptyMap<String, Any?>())
    }

    @Test
    fun `another tenant's data is refused and its content is not in the message`() {
        val e = assertThrows<IllegalStateException> {
            builder.build(request(clientData = listOf(ClientData(tenantB, PROFILE, mapOf("sector" to "s3cr3t")))))
        }
        assertThat(e.message).doesNotContain("s3cr3t").doesNotContain(tenantB.value.toString())
    }

    @Test
    fun `a control in the evaluation that is not in the catalogue is refused`() {
        assertThrows<IllegalArgumentException> { builder.build(request(statuses = mapOf("C-9" to GAP))) }
    }
}

/** Always the same tenant; runAs is not used by the builder. */
internal class FixedTenant(private val tenant: TenantId) : TenantContext {
    override fun current() = tenant
    override fun <T> runAs(tenantId: TenantId, block: () -> T): T = error("not used")
    override fun <T> runAs(event: DomainEvent, block: () -> T): T = error("not used")
}
