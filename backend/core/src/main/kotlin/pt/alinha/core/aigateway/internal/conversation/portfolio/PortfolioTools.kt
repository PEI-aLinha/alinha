package pt.alinha.core.aigateway.internal.conversation.portfolio

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import pt.alinha.core.access.Permissions
import pt.alinha.core.aigateway.AssistantFact
import pt.alinha.core.aigateway.AssistantParamSpec
import pt.alinha.core.aigateway.AssistantParamType
import pt.alinha.core.aigateway.internal.AssistantParams
import pt.alinha.core.aigateway.internal.OrganizationContextCollector
import pt.alinha.core.aigateway.internal.conversation.ConversationRepository
import pt.alinha.core.aigateway.internal.conversation.ConversationStatus
import pt.alinha.core.aigateway.internal.conversation.OrganizationNames
import pt.alinha.core.tenant.AssignedTenantReads
import pt.alinha.core.tenant.TenantContext
import pt.alinha.pluginapi.TenantId
import java.util.UUID

/** What a portfolio tool found. [status] is `ok`, `not_found`, `invalid`, `denied` or `error`. */
data class PortfolioToolResult(val status: String, val facts: List<AssistantFact> = emptyList(), val subject: String? = null)

/**
 * The portfolio assistant's tools (ADR 0028): read-only, run on the request thread outside a transaction, because each
 * binds the consultant's organizations itself ([AssignedTenantReads]).
 * - [SUMMARY]: one line per client, from the core's own data.
 * - [OVERVIEW]: what the plugins say about ONE client. `organization_id` is required and is checked here, against the
 *   token's `tenants` claim, never trusted from the model. Anything else is `invalid`, with nothing that says whether
 *   such an organization exists.
 * Each result is about a single organization and says so: the model must never merge two clients' facts.
 */
@Component
class PortfolioTools(
    private val reads: AssignedTenantReads,
    private val tenants: TenantContext,
    private val permissions: Permissions,
    private val conversations: ConversationRepository,
    private val names: OrganizationNames,
    private val collector: OrganizationContextCollector,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    data class Definition(val name: String, val label: String, val progress: String, val description: String, val params: List<AssistantParamSpec>) {
        fun toMap(): Map<String, Any?> = mapOf(
            "name" to name,
            "description" to description,
            "parameters" to mapOf(
                "type" to "object",
                "properties" to params.associate { it.name to AssistantParams.schema(it) },
                "required" to params.filter { it.required }.map { it.name },
                "additionalProperties" to false,
            ),
        )
    }

    private val organizationId = AssistantParamSpec(
        ORGANIZATION_ID, AssistantParamType.STRING, required = true, maxLength = UUID_LENGTH,
        description = "The id of the client organization, exactly as the summary tool lists it.",
    )

    val definitions: List<Definition> = listOf(
        Definition(
            SUMMARY, "Resumo dos clientes", "A ver os seus clientes…",
            "One line per client organization of the consultant: conversations waiting for the consultant and answers waiting " +
                "for review, with the organization id to use in other tools. Start here for questions across clients.",
            emptyList(),
        ),
        Definition(
            OVERVIEW, "Dados de um cliente", "A ver os dados do cliente…",
            "What the platform knows about ONE client organization (assessment, risks, assets, roadmap, as far as the " +
                "consultant may read them). Every fact belongs to that client alone: never combine or compare it with another client's.",
            listOf(organizationId),
        ),
    )

    fun definition(name: String): Definition? = definitions.firstOrNull { it.name == name }

    /** [args] are already checked against the tool's params; the organization is still checked against the token here. */
    fun run(name: String, args: Map<String, Any?>): PortfolioToolResult {
        if (!permissions.has("portfolio", "read")) return PortfolioToolResult(DENIED)
        return try {
            when (name) {
                SUMMARY -> summary()
                OVERVIEW -> overview(args[ORGANIZATION_ID])
                else -> PortfolioToolResult(INVALID)
            }
        } catch (error: Exception) {
            // Only the type: the message may carry a client's data.
            log.warn("Portfolio tool {} failed ({})", name, error.javaClass.simpleName)
            PortfolioToolResult(ERROR)
        }
    }

    private fun summary(): PortfolioToolResult {
        val lines = reads.readEach {
            Line(
                names.current(),
                conversations.findByStatus(ConversationStatus.HANDED_OFF).count { it.handoffActive },
                conversations.findByStatus(ConversationStatus.AWAITING_REVIEW).size,
            )
        }.entries.sortedWith(compareByDescending<Map.Entry<TenantId, Line>> { it.value.waiting + it.value.review }.thenBy { it.key.value })
        val facts = lines.take(MAX_CLIENTS).map { (tenant, line) ->
            AssistantFact(
                line.name,
                "id ${tenant.value}; ${line.waiting} conversas à espera do consultor; ${line.review} respostas por rever",
            )
        }
        return if (facts.isEmpty()) PortfolioToolResult(NOT_FOUND) else PortfolioToolResult(OK, facts)
    }

    private fun overview(raw: Any?): PortfolioToolResult {
        val tenant = assigned(raw) ?: return PortfolioToolResult(INVALID)
        val (name, sections) = reads.readOne(tenant) { names.current() to collector.collect() }
        val facts = buildList {
            add(AssistantFact("Cliente", "$name. Todos os factos abaixo são só deste cliente: não os misturar com os de outro."))
            for (section in sections) {
                val label = section["label"] as? String ?: continue
                for (fact in section["facts"] as? List<*> ?: continue) {
                    val map = fact as? Map<*, *> ?: continue
                    add(AssistantFact("$label: ${map["label"]}", map["value"].toString()))
                }
            }
        }
        return if (facts.size <= 1) PortfolioToolResult(NOT_FOUND) else PortfolioToolResult(OK, facts, name)
    }

    /** The organization [raw] names, only when it is one of the token's own (`tenants` claim); null otherwise, for any reason. */
    private fun assigned(raw: Any?): TenantId? {
        val id = (raw as? String)?.trim()?.takeIf { it.length == UUID_LENGTH }?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            ?: return null
        return TenantId(id).takeIf { it in tenants.assignedTenants() }
    }

    private data class Line(val name: String, val waiting: Int, val review: Int)

    companion object {
        const val SUMMARY = "clients_summary"
        const val OVERVIEW = "client_overview"
        const val ORGANIZATION_ID = "organization_id"
        const val OK = "ok"
        const val NOT_FOUND = "not_found"
        const val INVALID = "invalid"
        const val DENIED = "denied"
        const val ERROR = "error"
        /** The labels of the sections a stored answer cites (`org:<tool>`), for the page. */
        val LABELS = mapOf("org:clients-summary" to "Resumo dos clientes", "org:client-overview" to "Dados de um cliente")
        private const val MAX_CLIENTS = 15
        private const val UUID_LENGTH = 36
    }
}
