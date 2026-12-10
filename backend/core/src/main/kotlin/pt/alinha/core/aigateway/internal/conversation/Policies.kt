package pt.alinha.core.aigateway.internal.conversation

import org.springframework.core.io.ClassPathResource
import org.springframework.stereotype.Component
import pt.alinha.core.aigateway.PolicyQuestion
import pt.alinha.core.aigateway.PolicyType
import tools.jackson.databind.JsonNode
import tools.jackson.dataformat.yaml.YAMLMapper

/**
 * The policies the assistant can draft (RF23, US18): `contracts/assistant/policies.v1.yaml`, shipped in the jar and read
 * at runtime (RNF18: data, not code). Trusted: it is the core's own, unlike the person's answers.
 */
@Component
class PolicyCatalogue {
    private val loaded: Loaded by lazy { load() }

    fun all(): List<PolicyType> = loaded.policies

    fun find(id: String): PolicyType? = loaded.policies.firstOrNull { it.id == id }

    /** The longest answer to one question. */
    val maxAnswerLength: Int get() = loaded.maxAnswerLength

    private data class Loaded(val policies: List<PolicyType>, val maxAnswerLength: Int)

    private fun load(): Loaded {
        val resource = ClassPathResource(RESOURCE)
        require(resource.exists()) { "No policy catalogue $RESOURCE" }
        val root = resource.inputStream.use { YAMLMapper.builder().build().readTree(it) }
        val policies = root.get("policies").toList().map(::policyOf)
        require(policies.map { it.id }.toSet().size == policies.size) { "duplicate policy id in $RESOURCE" }
        return Loaded(policies, root.get("limits")?.get("maxAnswerLength")?.asInt() ?: DEFAULT_MAX_ANSWER)
    }

    private fun policyOf(node: JsonNode): PolicyType {
        val questions = node.get("questions").toList().map { PolicyQuestion(it.get("id").asString(), it.get("label").asString()) }
        require(questions.map { it.id }.toSet().size == questions.size) { "duplicate question id in policy ${node.get("id").asString()}" }
        return PolicyType(
            id = node.get("id").asString(),
            title = node.get("title").asString(),
            description = node.get("description")?.asString().orEmpty(),
            legislation = node.get("legislation")?.toList().orEmpty().map { it.asString() },
            questions = questions,
        )
    }

    private companion object {
        const val RESOURCE = "contracts/assistant/policies.v1.yaml"
        const val DEFAULT_MAX_ANSWER = 500
    }
}
