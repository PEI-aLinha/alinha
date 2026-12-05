package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pt.alinha.core.aigateway.AiRequest
import pt.alinha.core.aigateway.AiTask
import pt.alinha.core.aigateway.ClientData
import pt.alinha.core.aigateway.ClientDataKind.DOCUMENT
import pt.alinha.core.aigateway.ClientDataKind.PROFILE
import pt.alinha.core.compliance.ControlStatus
import pt.alinha.core.compliance.ControlStatus.COMPLIANT
import pt.alinha.core.compliance.ControlStatus.GAP
import pt.alinha.core.compliance.ControlStatus.PARTIAL
import pt.alinha.core.compliance.Evaluation
import pt.alinha.pluginapi.TenantId
import java.util.UUID

class AiContextBuilderTest {
    private val tenantA = TenantId(UUID.randomUUID())
    private val tenantB = TenantId(UUID.randomUUID())
    private val builder = AiContextBuilder(FixedTenant(tenantA))

    private fun request(
        statuses: Map<String, ControlStatus> = mapOf("C-1" to COMPLIANT, "C-2" to GAP),
        clientData: List<ClientData> = emptyList(),
        evaluation: Evaluation = aiEvaluation(statuses),
    ) = AiRequest(AiTask.ROADMAP, AI_CATALOGUE, evaluation, clientData)

    @Test
    fun `actions are the gaps, in the contract's shape, with the control id as id`() {
        val ctx = builder.build(request(statuses = mapOf("C-1" to COMPLIANT, "C-2" to GAP, "C-3" to PARTIAL)))

        assertThat(ctx["actions"]).isEqualTo(
            listOf(
                mapOf("id" to "C-2", "title" to "Título C-2", "status" to "gap", "level" to "basic", "reference" to "Ref R-1"),
                mapOf("id" to "C-3", "title" to "Título C-3", "status" to "partial", "level" to "basic", "reference" to "Ref R-2"),
            ),
        )
    }

    @Test
    fun `a gap with several requirements joins their references, and one with none has no reference`() {
        val evaluation = aiEvaluation(mapOf("C-1" to GAP, "C-2" to GAP)).let { e ->
            e.copy(gaps = listOf(e.gaps[0].copy(requirementIds = listOf("R-1", "R-2")), e.gaps[1].copy(requirementIds = emptyList())))
        }

        @Suppress("UNCHECKED_CAST")
        val actions = builder.build(request(evaluation = evaluation))["actions"] as List<Map<String, Any?>>

        assertThat(actions[0]["reference"]).isEqualTo("Ref R-1; Ref R-2")
        assertThat(actions[1]).doesNotContainKey("reference")
    }

    @Test
    fun `the status comes from the Compliance Engine's gaps, not from the client`() {
        val evaluation = aiEvaluation(mapOf("C-1" to COMPLIANT, "C-2" to COMPLIANT)).copy(gaps = emptyList())

        assertThat(builder.build(request(evaluation = evaluation))["actions"]).isEqualTo(emptyList<Any>())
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

        assertThat(ctx.keys).containsExactly("assessment", "actions", "untrusted")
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
    fun `a gap whose control is not in the catalogue is refused`() {
        assertThrows<IllegalArgumentException> { builder.build(request(statuses = mapOf("C-9" to GAP))) }
    }

    @Test
    fun `an evaluation of another catalogue version is refused`() {
        assertThrows<IllegalArgumentException> {
            builder.build(request(evaluation = aiEvaluation(mapOf("C-2" to GAP)).copy(catalogueVersion = 2)))
        }
    }
}
