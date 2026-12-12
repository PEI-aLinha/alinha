package pt.alinha.core.aigateway.internal.conversation.portfolio

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.method.HandlerMethod
import org.springframework.web.servlet.HandlerExceptionResolver
import tools.jackson.databind.json.JsonMapper
import pt.alinha.core.aigateway.internal.conversation.CapturedResponse
import pt.alinha.core.aigateway.internal.conversation.EventStream
import pt.alinha.core.aigateway.internal.conversation.ProblemRequest
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import pt.alinha.core.access.RequiresPermission
import pt.alinha.core.aigateway.ProposedActionState
import pt.alinha.core.aigateway.internal.conversation.ActionResultRequest
import pt.alinha.core.aigateway.internal.conversation.InvalidConversationInputException
import pt.alinha.core.tenant.TenantAgnostic
import java.security.Principal
import java.util.UUID

data class PortfolioSendRequest(val text: String? = null)

/**
 * The consultant's portfolio assistant (ADR 0028), under `/api/assistant/portfolio/conversations`. Tenant-agnostic like
 * the handoff inbox (ADR 0010): the organizations are those of the token's `tenants` claim, never the request's, and
 * the tools check that. It never changes a client's data: it proposes cards, and the page makes the request as the consultant (ADR 0030).
 */
@TenantAgnostic
@RestController
@RequestMapping("/api/assistant/portfolio/conversations")
class PortfolioAssistantController(
    private val conversations: PortfolioConversations,
    private val json: JsonMapper,
    @Qualifier("handlerExceptionResolver") private val exceptionResolver: HandlerExceptionResolver,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @RequiresPermission("portfolio", "read")
    @GetMapping
    fun list(principal: Principal): PortfolioConversationList = conversations.list(principal.name)

    @RequiresPermission("portfolio", "read")
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    fun create(principal: Principal): PortfolioConversationView = conversations.create(principal.name)

    @RequiresPermission("portfolio", "read")
    @GetMapping("/{id}")
    fun get(principal: Principal, @PathVariable id: UUID): PortfolioConversationView = conversations.get(principal.name, id)

    @RequiresPermission("portfolio", "read")
    @DeleteMapping("/{id}")
    fun delete(principal: Principal, @PathVariable id: UUID): ResponseEntity<Void> {
        conversations.delete(principal.name, id)
        return ResponseEntity.noContent().build()
    }

    @RequiresPermission("portfolio", "read")
    @PostMapping("/{id}/messages")
    fun send(principal: Principal, @PathVariable id: UUID, @RequestBody request: PortfolioSendRequest): PortfolioConversationView =
        conversations.send(principal.name, id, validated(request))

    /**
     * [send] as Server-Sent Events, like the client assistant's (ADR 0020): `status` events (`consulting`, with the
     * tool's own text, never the model's) as the tools run, then ONE `message` (the exact body of [send]) or one `error`
     * (the problem JSON, from the same exception handlers). No model token is streamed. Invalid input is refused with the
     * plain problem response, before the stream starts. The work runs on the request thread, like [send].
     */
    @RequiresPermission("portfolio", "read")
    @PostMapping("/{id}/messages/stream", produces = [MediaType.TEXT_EVENT_STREAM_VALUE, MediaType.APPLICATION_JSON_VALUE, "application/problem+json"])
    fun sendStream(
        principal: Principal,
        @PathVariable id: UUID,
        @RequestBody request: PortfolioSendRequest,
        servletRequest: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        val text = validated(request)
        val stream = EventStream(response, json)
        response.status = HttpStatus.OK.value()
        response.contentType = MediaType.TEXT_EVENT_STREAM_VALUE
        response.characterEncoding = "UTF-8"
        response.setHeader("Cache-Control", "no-cache, no-transform")
        // Proxies (Nginx) must not buffer the events.
        response.setHeader("X-Accel-Buffering", "no")
        var step = 0
        try {
            val view = conversations.send(principal.name, id, text) { label ->
                stream.send("status", mapOf("stage" to CONSULTING, "label" to label, "step" to ++step))
            }
            stream.send("message", view)
        } catch (e: Exception) {
            stream.send("error", problemOf(e, servletRequest))
        }
    }

    /**
     * The page reports what the consultant did with a card (ADR 0030): `executed` once it made the card's request for the card's
     * client (with `X-Alinha-Tenant: <organizationId>`, as the consultant, so that client's endpoint checked the permission and
     * wrote its own audit entry), `dismissed` or `failed`. `params` are the values the consultant typed in the card. Recorded
     * once: a second report is `409`. The core never runs the operation.
     */
    @RequiresPermission("portfolio", "read")
    @PostMapping("/{id}/actions/{actionId}/result")
    fun actionResult(
        principal: Principal,
        @PathVariable id: UUID,
        @PathVariable actionId: UUID,
        @RequestBody request: ActionResultRequest,
    ): PortfolioConversationView {
        val outcome = ProposedActionState.of(request.outcome ?: "")?.takeIf { it != ProposedActionState.PENDING && it != ProposedActionState.SUPERSEDED }
            ?: throw InvalidConversationInputException("outcome", "O resultado indicado não é válido.")
        return conversations.reportActionResult(principal.name, id, actionId, outcome, request.params)
    }

    private fun validated(request: PortfolioSendRequest): String {
        val text = request.text?.trim().orEmpty()
        if (text.length !in 1..MAX_QUESTION || !LETTER.containsMatchIn(text)) {
            throw InvalidConversationInputException("text", "Escreva a sua pergunta, até $MAX_QUESTION caracteres.")
        }
        return text
    }

    /** The problem JSON the exception would have had as a plain response, through the very same exception handlers. */
    private fun problemOf(e: Exception, request: HttpServletRequest): Any {
        val captured = CapturedResponse()
        val handler = HandlerMethod(this, PortfolioAssistantController::class.java.methods.first { it.name == "send" })
        val resolved = exceptionResolver.resolveException(ProblemRequest(request), captured.response, handler, e)
        if (resolved == null || captured.bytes().isEmpty()) {
            log.error("Portfolio assistant stream failed", e)
            return mapOf("status" to 500, "code" to "INTERNAL_ERROR", "title" to "Internal Server Error")
        }
        return json.readTree(captured.bytes())
    }

    private companion object {
        const val MAX_QUESTION = 1000
        const val CONSULTING = "consulting"
        val LETTER = Regex("\\p{L}")
    }
}
