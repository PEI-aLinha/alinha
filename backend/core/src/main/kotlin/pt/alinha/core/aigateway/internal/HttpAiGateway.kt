package pt.alinha.core.aigateway.internal

import io.micrometer.observation.ObservationRegistry
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.core.ParameterizedTypeReference
import org.springframework.http.MediaType
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientException
import pt.alinha.core.aigateway.AiDraft
import pt.alinha.core.aigateway.AiDraftItem
import pt.alinha.core.aigateway.AiGateway
import pt.alinha.core.aigateway.AiServiceException
import java.time.Duration
import java.time.OffsetDateTime

private val CONNECT_TIMEOUT: Duration = Duration.ofSeconds(2)
/** Above the AI Service's own LLM timeout (LLM_TIMEOUT_SECONDS, 30 s by default), so its 504 arrives first. */
private val READ_TIMEOUT: Duration = Duration.ofSeconds(45)
private const val DRAFTS = "/v1/drafts"
/** The AI Service's limits on `context.actions` (ai_service/structured.py): beyond them it answers 422. */
private const val MAX_ACTIONS = 100
private const val MAX_ID_CHARS = 200
private val JSON_OBJECT = object : ParameterizedTypeReference<Map<String, Any?>>() {}

/**
 * The AI Gateway's transport to the AI Service (contracts/ai/ai-service.v1.yaml, RNF11): sends the service token,
 * checks the request before sending it and the answer before trusting it ([AiContractValidator]), and maps it to
 * [AiDraft]. For a structured task it also checks that the items name exactly the actions that were sent.
 *
 * Not here yet (#33): building the context from tenant data, redaction (RNF13) and the audit of the provenance
 * (RNF14). Until then it is not wired: only `alinha.ai-service.enabled=true` creates the bean, and whoever calls it
 * must pass an already redacted context.
 *
 * Nothing from the context or the draft is logged or put in an exception message: only the task, codes and statuses.
 */
@Component
@ConditionalOnProperty("alinha.ai-service.enabled", havingValue = "true")
@EnableConfigurationProperties(AiServiceProperties::class)
class HttpAiGateway internal constructor(
    private val properties: AiServiceProperties,
    private val validator: AiContractValidator,
    restClientBuilder: RestClient.Builder,
) : AiGateway {

    /** With the application's observation registry, so the calls get `http.client.requests` metrics and traces. */
    @Autowired
    constructor(
        properties: AiServiceProperties,
        validator: AiContractValidator,
        observations: ObjectProvider<ObservationRegistry>,
    ) : this(
        properties,
        validator,
        RestClient.builder()
            .requestFactory(
                SimpleClientHttpRequestFactory().apply {
                    setConnectTimeout(CONNECT_TIMEOUT)
                    setReadTimeout(READ_TIMEOUT)
                },
            )
            .observationRegistry(observations.getIfAvailable { ObservationRegistry.NOOP }),
    )

    private val log = LoggerFactory.getLogger(javaClass)
    private val http = restClientBuilder.baseUrl(properties.baseUrl.trimEnd('/')).build()

    override fun draft(task: String, context: Map<String, Any?>): AiDraft {
        if (properties.token.isBlank()) throw AiServiceException(NOT_CONFIGURED)
        val request = mapOf("task" to task, "context" to context)
        validator.validate("DraftRequest", request) // a caller's bug: thrown as is, nothing is sent
        if (task in STRUCTURED_TASKS) requireActions(context)

        val reply = try {
            http.post().uri(DRAFTS)
                .contentType(MediaType.APPLICATION_JSON)
                .headers { it.setBearerAuth(properties.token) }
                .body(request)
                .exchange { _, response ->
                    // An unreadable body is treated like a missing one: the status decides what is reported.
                    val body = runCatching { response.bodyTo(JSON_OBJECT) }.getOrNull()
                    Reply(response.statusCode.value(), body)
                }
        } catch (e: RestClientException) {
            log.warn("AI Service unreachable for task {}: {}", task, e.javaClass.simpleName)
            throw AiServiceException(UNAVAILABLE, cause = e)
        }

        if (reply.status != 200) throw failure(task, reply)
        val body = reply.body ?: throw invalid(task, reply.status, "no body")
        try {
            validator.validate("AiDraft", body)
        } catch (e: IllegalArgumentException) {
            // The message lists locations and keywords only (AiContractValidator), never the draft's content.
            log.warn("AI Service draft for task {} refused: {}", task, e.message)
            throw AiServiceException(INVALID_RESPONSE, reply.status, e)
        }
        val draft = toDraft(body)
        checkItems(task, context, draft)
        return draft
    }

    private fun failure(task: String, reply: Reply): AiServiceException {
        val error = reply.body?.takeIf { runCatching { validator.validate("Error", it) }.isSuccess }
        val code = error?.get("code") as String? ?: INVALID_RESPONSE
        log.warn("AI Service refused task {}: HTTP {} {}", task, reply.status, code)
        return AiServiceException(code, reply.status)
    }

    private fun invalid(task: String, status: Int, why: String): AiServiceException {
        log.warn("AI Service draft for task {} refused: {}", task, why)
        return AiServiceException(INVALID_RESPONSE, status)
    }

    /** A structured task needs 1 to [MAX_ACTIONS] actions in `context["actions"]`, each with a unique, short string id. */
    private fun requireActions(context: Map<String, Any?>) {
        val actions = context["actions"]
        require(actions is List<*> && actions.isNotEmpty()) { "context.actions must be a non-empty list" }
        require(actions.size <= MAX_ACTIONS) { "context.actions has more than $MAX_ACTIONS actions" }
        val ids = actions.map { ((it as? Map<*, *>)?.get("id") as? String)?.takeIf(String::isNotBlank) }
        require(ids.none { it == null }) { "every action needs a non-blank string id" }
        require(ids.all { it!!.length <= MAX_ID_CHARS }) { "an action id has more than $MAX_ID_CHARS characters" }
        require(ids.toSet().size == ids.size) { "action ids must be unique" }
    }

    /**
     * The AI Service checks the items too, but its answer is untrusted until the core has checked it (#33):
     * - a structured task ([STRUCTURED_TASKS]) must answer with one item per action sent, each once;
     * - a ranked one must give the ranks 1..n without ties (the contract alone only says rank >= 1), and an unranked
     *   one no rank at all;
     * - any other task may have items only for the actions it sent.
     */
    private fun checkItems(task: String, context: Map<String, Any?>, draft: AiDraft) {
        val ranked = STRUCTURED_TASKS[task]
        if (ranked == null && draft.items.isEmpty()) return
        val sent = (context["actions"] as? List<*>).orEmpty().map { (it as? Map<*, *>)?.get("id") }
        val received = draft.items.map { it.actionId }
        if (received.isEmpty() || received.size != sent.size || received.toSet() != sent.toSet() ||
            received.toSet().size != received.size
        ) {
            throw invalid(task, 200, "items do not match the actions sent")
        }
        if (ranked == true && draft.items.map { it.rank }.sortedBy { it ?: 0 } != (1..received.size).toList()) {
            throw invalid(task, 200, "ranks are not 1..n without ties")
        }
        if (ranked == false && draft.items.any { it.rank != null }) {
            throw invalid(task, 200, "ranks in an unranked task")
        }
    }

    /** [body] has passed the contract's AiDraft schema, so every required field is there with its type. */
    @Suppress("UNCHECKED_CAST")
    private fun toDraft(body: Map<String, Any?>) = AiDraft(
        text = body["text"] as String,
        model = body["model"] as String,
        promptVersion = body["promptVersion"] as String,
        sources = body["sources"] as List<String>,
        generatedAt = OffsetDateTime.parse(body["generatedAt"] as String).toInstant(),
        aiGenerated = body["aiGenerated"] as Boolean,
        requiresHumanReview = body["requiresHumanReview"] as Boolean,
        items = (body["items"] as List<Map<String, Any?>>?).orEmpty().map { item ->
            AiDraftItem(
                actionId = item["actionId"] as String,
                rank = (item["rank"] as Number?)?.toInt(),
                rationale = item["rationale"] as String,
                sources = item["sources"] as List<String>,
            )
        },
    )

    private data class Reply(val status: Int, val body: Map<String, Any?>?)

    private companion object {
        /** Tasks whose answer is one item per action of `context["actions"]`, and whether they are ranked. */
        val STRUCTURED_TASKS = mapOf("roadmap" to true, "explanation" to false)
        const val NOT_CONFIGURED = "not_configured"
        const val UNAVAILABLE = "unavailable"
        const val INVALID_RESPONSE = "invalid_response"
    }
}
