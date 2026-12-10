package pt.alinha.core.aigateway.internal

import com.networknt.schema.path.NodePath
import com.networknt.schema.path.PathType
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import pt.alinha.core.contracts.ContractExamples
import pt.alinha.core.contracts.violations
import org.springframework.core.io.ClassPathResource
import tools.jackson.dataformat.yaml.YAMLMapper
import tools.jackson.databind.json.JsonMapper

/** The core's side of contracts/ai, checked against the examples the AI Service tests also use. */
class AiContractValidatorTest {
    private val json = JsonMapper.builder().build()
    private val validator = AiContractValidator(json)
    private val examples = ContractExamples.of("ai")

    /** contracts/ai/examples/ai-service.v1/<Schema>/... → <Schema> */
    private val String.schemaName get() = substringAfterLast('/')

    @TestFactory
    fun `every AI example is accepted or refused as its folder says`() = examples.map { example ->
        DynamicTest.dynamicTest(example.name) {
            val body = example.document(json)
            if (example.valid) {
                assertDoesNotThrow { validator.validate(example.contract.schemaName, body) }
            } else {
                val e = assertThrows<IllegalArgumentException> { validator.validate(example.contract.schemaName, body) }
                // Refused for the reason the example exists, not by accident.
                assertThat(violations(example.contract.schemaName, e.message)).isEqualTo(example.expectedErrors)
            }
        }
    }

    @Test
    fun `the action limits checked before sending are the contract's`() {
        // The AI Service tests its own constants against the same keywords (test_structured.py).
        val contract = ClassPathResource("contracts/ai/ai-service.v1.yaml").inputStream.use { YAMLMapper.builder().build().readTree(it) }
        val actions = contract.at("/components/schemas/DraftRequest/properties/context/properties/actions")

        assertThat(actions.at("/maxItems").asInt()).isEqualTo(MAX_ACTIONS)
        assertThat(actions.at("/items/properties/id/maxLength").asInt()).isEqualTo(MAX_ACTION_ID_CHARS)
    }

    @Test
    fun `the question's history and organization limits are the contract's`() {
        val contract = ClassPathResource("contracts/ai/ai-service.v1.yaml").inputStream.use { YAMLMapper.builder().build().readTree(it) }
        val untrusted = contract.at("/components/schemas/DraftRequest/properties/context/properties/untrusted/properties")
        val section = untrusted.at("/organization/items/properties")

        assertThat(untrusted.at("/history/maxItems").asInt()).isEqualTo(QuestionContextBuilder.MAX_HISTORY_TURNS)
        assertThat(untrusted.at("/history/items/properties/text/maxLength").asInt()).isEqualTo(QuestionContextBuilder.MAX_TURN_CHARS)
        assertThat(section.at("/label/maxLength").asInt()).isEqualTo(OrganizationContextCollector.MAX_LABEL_CHARS)
        assertThat(section.at("/facts/maxItems").asInt()).isEqualTo(pt.alinha.core.aigateway.AssistantContextSection.MAX_FACTS)
        assertThat(section.at("/facts/items/properties/label/maxLength").asInt()).isEqualTo(OrganizationContextCollector.MAX_LABEL_CHARS)
        assertThat(section.at("/facts/items/properties/value/maxLength").asInt()).isEqualTo(OrganizationContextCollector.MAX_VALUE_CHARS)
    }

    @Test
    fun `the assistant's limits are the contract's, and the new draft fields are accepted`() {
        val contract = ClassPathResource("contracts/ai/ai-service.v1.yaml").inputStream.use { YAMLMapper.builder().build().readTree(it) }
        val assistant = contract.at("/components/schemas/DraftRequest/properties/context/properties/assistant/properties")
        assertThat(assistant.at("/actions/maxItems").asInt()).isEqualTo(AssistantActions.MAX_CONTEXT_ACTIONS)
        assertThat(assistant.at("/page/properties/route/maxLength").asInt()).isEqualTo(200)
        val proposals = contract.at("/components/schemas/AiDraft/properties/proposedActions/maxItems").asInt()
        assertThat(proposals).isEqualTo(AssistantActions.MAX_PROPOSALS)

        val draft = examples.first { it.valid && it.contract.schemaName == "AiDraft" }.document(json) +
            mapOf(
                "answerKind" to "guidance",
                "proposedActions" to listOf(mapOf("actionId" to "open-page", "params" to mapOf("page" to "risks"))),
                "handoff" to mapOf("suggested" to true, "reason" to "low_confidence"),
            )
        assertDoesNotThrow { validator.validate("AiDraft", draft) }
        listOf(
            draft + ("answerKind" to "poetry"),
            draft + ("handoff" to mapOf("suggested" to true, "reason" to "boredom")),
            draft + ("handoff" to mapOf("reason" to "requested")),
            draft + ("proposedActions" to List(4) { mapOf("actionId" to "open-page", "params" to emptyMap<String, Any>()) }),
            draft + ("proposedActions" to listOf(mapOf("actionId" to "Open Page", "params" to emptyMap<String, Any>()))),
        ).forEach { bad -> assertThrows<IllegalArgumentException> { validator.validate("AiDraft", bad) } }
    }

    @Test
    fun `the request and the draft both have valid and invalid examples`() {
        val bySchema = examples.groupBy { it.contract.schemaName }
        assertThat(bySchema.keys).contains("DraftRequest", "AiDraft")
        bySchema.forEach { (schema, cases) -> assertThat(cases.map { it.valid }).describedAs(schema).contains(true, false) }
    }

    @Test
    fun `error message names the field but never echoes the body`() {
        val secret = "s3cr3t-draft-text"
        val draft = examples.first { it.valid && it.contract.schemaName == "AiDraft" }.document(json)

        val e = assertThrows<IllegalArgumentException> {
            validator.validate("AiDraft", draft - "sources" + ("generatedAt" to secret) + ("model" to listOf(secret)))
        }

        assertThat(e.message).contains("required sources", "/generatedAt: format", "/model: type").doesNotContain(secret)
    }

    @Test
    fun `a location shows array indexes and declared keys, never a key taken from the body`() {
        val path = NodePath(PathType.JSON_POINTER).append("context").append("s3cr3t-tenant-key").append(2).append("title")

        assertThat(maskedLocation(path, setOf("context", "title"))).isEqualTo("/context/*/2/title")
        assertThat(maskedLocation(NodePath(PathType.JSON_POINTER), emptySet())).isEqualTo("/")
    }

    @Test
    fun `a body Jackson cannot turn into JSON is refused without echoing it`() {
        val e = assertThrows<IllegalArgumentException> { validator.validate("DraftRequest", mapOf("context" to Unserializable())) }
        assertThat(e.message).startsWith("DraftRequest: body is not JSON (").doesNotContain("s3cr3t")
    }

    @Test
    fun `an unknown schema name is refused`() {
        val e = assertThrows<IllegalArgumentException> { validator.validate("NoSuchSchema", emptyMap()) }
        assertThat(e.message).contains("No schema NoSuchSchema")
    }
}

/** Jackson calls the getter while building the tree, and wraps what it throws in a JacksonException. */
private class Unserializable {
    @Suppress("unused")
    val value: String get() = error("s3cr3t")
}
