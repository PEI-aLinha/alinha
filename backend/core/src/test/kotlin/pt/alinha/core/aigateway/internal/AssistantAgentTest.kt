package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.context.ApplicationEventPublisher
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.support.SimpleTransactionStatus
import org.springframework.transaction.support.TransactionOperations
import pt.alinha.core.access.Permissions
import pt.alinha.core.aigateway.AiDraftRejection
import pt.alinha.core.aigateway.AssistantActionProvider
import pt.alinha.core.aigateway.AssistantEntity
import pt.alinha.core.aigateway.AiQuestionRequest
import pt.alinha.core.aigateway.AiServiceUnavailableException
import pt.alinha.core.aigateway.AssistantCaller
import pt.alinha.core.aigateway.AssistantContextProvider
import pt.alinha.core.aigateway.AssistantContextSection
import pt.alinha.core.aigateway.AssistantFact
import pt.alinha.core.aigateway.AssistantParamSpec
import pt.alinha.core.aigateway.AssistantParamType
import pt.alinha.core.aigateway.AssistantPermissionSpec
import pt.alinha.core.aigateway.AssistantTool
import pt.alinha.core.aigateway.AssistantToolResult
import pt.alinha.core.aigateway.AssistantToolSpec
import pt.alinha.core.audit.AiProvenance
import pt.alinha.core.audit.AuditTrail
import pt.alinha.core.compliance.CatalogueRegistry
import pt.alinha.core.tenant.TenantContext
import pt.alinha.pluginapi.DomainEvent
import pt.alinha.pluginapi.TenantId
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.util.UUID
import org.springframework.security.core.context.SecurityContextHolder

/** A tool whose answer and permission the test chooses; records every run. */
class ScriptedTool(
    name: String,
    label: String = "Ativos",
    progress: String? = null,
    resource: String = "asset",
    params: List<AssistantParamSpec> = emptyList(),
    var answer: (Map<String, Any?>) -> AssistantToolResult? = { AssistantToolResult(listOf(AssistantFact("Total", "3"))) },
) : AssistantTool {
    override val spec = AssistantToolSpec(name, label, "Lists the organization's $name.", AssistantPermissionSpec(resource, "read"), params, progress)
    val runs = mutableListOf<Map<String, Any?>>()
    var onCall: (AssistantCaller) -> Unit = {}

    override fun call(caller: AssistantCaller, args: Map<String, Any?>): AssistantToolResult? {
        onCall(caller)
        runs += args
        return answer(args)
    }
}

/** Records the definition of every transaction opened. */
class RecordingTransactions : PlatformTransactionManager {
    val opened = mutableListOf<TransactionDefinition>()

    override fun getTransaction(definition: TransactionDefinition?): TransactionStatus {
        opened += definition!!
        return SimpleTransactionStatus()
    }

    override fun commit(status: TransactionStatus) = Unit

    override fun rollback(status: TransactionStatus) = Unit
}

private const val SRV01_ID = "7d1c0c8e-1111-4a43-9f55-0d4f6f1b2c11"

/** ADR 0023: the core's tool loop, with the AI Service stubbed. */
class AssistantAgentTest {
    private val json = JsonMapper.builder().build()
    private val stub = StubAiService()
    private val clock = MutableClock()
    private val transactions = RecordingTransactions()
    private val granted = mutableSetOf("asset:read", "risk:read", "dashboard:read", "asset:create")
    private val permissions = object : Permissions {
        override fun has(resource: String, action: String) = "$resource:$action" in granted
    }
    private val tenant = TenantId(UUID.randomUUID())
    private val tenants = object : TenantContext {
        override fun current(): TenantId = tenant
        override fun <T> runAs(tenantId: TenantId, block: () -> T): T = error("not used")
        override fun <T> runAs(event: DomainEvent, block: () -> T): T = error("not used")
    }
    private val assets = ScriptedTool(
        "list_assets",
        params = listOf(
            AssistantParamSpec("criticality", AssistantParamType.ENUM, values = listOf("low", "high")),
            AssistantParamSpec("limit", AssistantParamType.INTEGER, minimum = 1, maximum = 10),
        ),
    )
    private val updates = object : AssistantActionProvider {
        override fun actions() = listOf(UPDATE_ASSET)
    }
    private val organization = object : AssistantContextProvider {
        override val id = "organization"
        override val label = "Organização"
        override fun contextFor(caller: AssistantCaller) = AssistantContextSection(listOf(AssistantFact("Setor", "Saúde")))
    }
    private val labels = mutableListOf<String>()

    private fun agent(
        vararg tools: AssistantTool = arrayOf(assets),
        properties: AssistantAgentProperties = AssistantAgentProperties(enabled = true),
        providers: List<AssistantActionProvider> = emptyList(),
    ): AssistantAgent {
        val actions = AssistantActions(providers, permissions)
        val gateway = DefaultAiGateway(
            tenants,
            AiContextBuilder(tenants),
            QuestionContextBuilder(
                CatalogueRegistry("../../frameworks", ApplicationEventPublisher {}, TransactionOperations.withoutTransaction())
                    .apply { onStartup() },
                OrganizationContextCollector(listOf(organization), tenants, permissions),
                assistantActions = actions,
            ),
            Redactor(),
            AiContractValidator(json),
            stub,
            AiOutputChecks(AiContractValidator(json), KnownSources(setOf(StubAiService.SOURCE))),
            NoAuditTools,
            AiRequestRepository(JdbcClient.create(DriverManagerDataSource())),
            AiServiceProperties(),
            actions,
        )
        return AssistantAgent(
            gateway, AssistantToolRegistry(tools.toList()), actions, tenants, permissions, Redactor(), transactions, properties, clock,
        )
    }

    private fun request(personal: Set<String> = emptySet()) = AiQuestionRequest(
        "Quantos ativos temos?", includeOrganizationContext = true, includeAssistantActions = true, personalData = personal,
    )

    private fun AssistantAgent.run(personal: Set<String> = emptySet()) = answer(request(personal)) { labels += it }

    private fun AssistantAgent.answered(personal: Set<String> = emptySet()) = run(personal) as AgentResult.Answered

    /** Answers each turn with the next of [steps], the last one again after that. */
    private fun script(vararg steps: Map<String, Any?>) {
        val queue = ArrayDeque(steps.toList())
        stub.turn = { if (queue.size > 1) queue.removeFirst() else queue.first() }
    }

    private fun pastSteps(body: Map<String, Any?>) = (body["steps"] as List<*>?).orEmpty().map { it as Map<*, *> }

    private fun results(body: Map<String, Any?>) =
        pastSteps(body).flatMap { step -> (step["results"] as List<*>).map { it as Map<*, *> } }

    private fun tools(body: Map<String, Any?>) = (body["tools"] as List<*>).map { it as Map<*, *> }

    private fun readTools(body: Map<String, Any?>) = tools(body).filter { !(it["name"] as String).startsWith("propose_") }

    private fun facts(result: Map<*, *>) = (result["facts"] as List<*>).map { it as Map<*, *> }

    private val final = StubAiService.finalStep("Temos 3 ativos [org:list-assets].", "org:list-assets")

    @Test
    fun `a tool that has a progress text is announced with it`() {
        val risks = ScriptedTool("list_risks", label = "Riscos", progress = "A ver os seus riscos mais altos…", resource = "asset")
        script(StubAiService.toolStep("list_risks" to emptyMap()), final)

        agent(risks).answered()

        assertThat(labels).containsExactly("A ver os seus riscos mais altos…")
    }

    @Test
    fun `a tool call is run and its result goes back with the same context and tools, everything echoed`() {
        script(StubAiService.toolStep("list_assets" to mapOf("criticality" to "high", "extra" to "x")), final)

        val answer = agent().answered()

        val (first, second) = stub.turns
        assertThat(second["context"]).isEqualTo(first["context"])
        assertThat(second["tools"]).isEqualTo(first["tools"])
        assertThat(pastSteps(first)).isEmpty()
        val step = pastSteps(second).single()
        assertThat(step["text"]).isEqualTo("Vou ver os dados.")
        assertThat(step["opaque"]).isEqualTo("state-1")
        // As the model wrote them: the core validates a copy, it does not rewrite the call.
        assertThat(step["toolCalls"]).isEqualTo(
            listOf(mapOf("id" to "call_1_0", "name" to "list_assets", "arguments" to mapOf("criticality" to "high", "extra" to "x"))),
        )
        assertThat(results(second).single()).isEqualTo(
            mapOf(
                "callId" to "call_1_0", "sectionId" to "org:list-assets", "label" to "Ativos", "status" to "ok",
                "facts" to listOf(mapOf("label" to "Total", "value" to "3")),
            ),
        )
        assertThat(assets.runs).containsExactly(mapOf("criticality" to "high"))
        assertThat(labels).containsExactly("A consultar: Ativos")
        assertThat(answer.draft!!.text).isEqualTo("Temos 3 ativos [org:list-assets].")
        assertThat(answer.draft!!.organizationSources.map { it.id to it.label }).containsExactly("org:list-assets" to "Ativos")
        assertThat(answer.steps).isEqualTo(2)
        assertThat(answer.tools).containsExactly("list_assets:ok")
    }

    @Test
    fun `a tool gets the token's sub of the person asking, and none without a signed-in person`() {
        var seen: String? = "unset"
        val own = ScriptedTool("list_assets").also { it.onCall = { caller -> seen = caller.subject } }
        script(StubAiService.toolStep("list_assets" to emptyMap()), final)
        val jwt = org.springframework.security.oauth2.jwt.Jwt.withTokenValue("t").header("alg", "none").subject("user-42").build()
        try {
            SecurityContextHolder.getContext().authentication =
                org.springframework.security.authentication.TestingAuthenticationToken(jwt, null).apply { isAuthenticated = true }
            agent(own).answered()
            assertThat(seen).isEqualTo("user-42")

            SecurityContextHolder.clearContext()
            script(StubAiService.toolStep("list_assets" to emptyMap()), final)
            agent(own).answered()
            assertThat(seen).isNull()
        } finally {
            SecurityContextHolder.clearContext()
        }
    }

    @Test
    fun `each tool runs in its own short read-only transaction`() {
        script(StubAiService.toolStep("list_assets" to emptyMap()), final)

        agent().answered()

        val opened = transactions.opened.single()
        assertThat(opened.isReadOnly).isTrue()
        assertThat(opened.timeout).isEqualTo(5)
    }

    @Test
    fun `the tools offered are described with a JSON schema built from the params`() {
        agent().answered()

        val tool = readTools(stub.turns.single()).single()
        assertThat(tool["name"]).isEqualTo("list_assets")
        assertThat(tool["parameters"]).isEqualTo(
            mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "criticality" to mapOf("type" to "string", "enum" to listOf("low", "high")),
                    "limit" to mapOf("type" to "integer", "minimum" to 1, "maximum" to 10),
                ),
                "required" to emptyList<String>(),
                "additionalProperties" to false,
            ),
        )
    }

    @Test
    fun `a tool the caller may not use is neither offered nor run`() {
        val risks = ScriptedTool("list_risks", "Riscos", resource = "secret")
        script(StubAiService.toolStep("list_risks" to emptyMap()), StubAiService.finalStep("Não consigo ver.", kind = "guidance"))

        val answer = agent(assets, risks).answered()

        assertThat(readTools(stub.turns.first()).map { it["name"] }).containsExactly("list_assets")
        assertThat(risks.runs).isEmpty()
        assertThat(results(stub.turns[1]).single()["status"]).isEqualTo("denied")
        assertThat(facts(results(stub.turns[1]).single())).isEmpty()
        assertThat(answer.tools).containsExactly("list_risks:denied")
    }

    @Test
    fun `a call to a name nobody registered is denied and its name is not kept`() {
        script(StubAiService.toolStep("Drop Everything!" to emptyMap()), StubAiService.finalStep("Não consigo.", kind = "guidance"))

        val answer = agent().answered()

        val result = results(stub.turns[1]).single()
        assertThat(result["sectionId"]).isEqualTo("org:unknown")
        assertThat(result["status"]).isEqualTo("denied")
        assertThat(answer.tools).containsExactly("unknown:denied")
    }

    private val inventory = ScriptedTool(
        "list_assets",
        answer = {
            AssistantToolResult(
                listOf(AssistantFact("SRV01", "criticidade: alta")),
                listOf(AssistantEntity("asset", SRV01_ID, "SRV01")),
            )
        },
    )

    private fun proposing(name: String, arguments: Map<String, Any?>, step: Int = 2) =
        StubAiService.toolStep(name to arguments, step = step, text = null, opaque = null)

    private fun offeredActions(body: Map<String, Any?>) =
        (((body["context"] as Map<*, *>)["assistant"] as Map<*, *>)["actions"] as List<*>).map { (it as Map<*, *>)["id"] }

    @Test
    fun `a proposal may change a record a tool returned in this turn, through its propose tool`() {
        granted += "asset:edit"
        script(
            StubAiService.toolStep("list_assets" to emptyMap()),
            proposing("propose_update_asset", mapOf("assetId" to "SRV01", "criticality" to "low")),
            final,
        )

        val answer = agent(inventory, providers = listOf(updates)).answered()

        assertThat(offeredActions(stub.turns.first())).contains("update-asset")
        val card = answer.draft!!.proposedActions.single()
        assertThat(card.request!!.path).isEqualTo("/risk-assets/assets/$SRV01_ID")
        assertThat(card.summary).isEqualTo("Alterar o ativo «SRV01».")
        val note = results(stub.turns[2]).last()
        assertThat(note["status"]).isEqualTo("ok")
        assertThat(facts(note).single()["value"] as String).startsWith("proposal recorded; the person will confirm it on a card")
        // Nothing new reaches the AI Service: no entity travels in a step.
        assertThat(json.writeValueAsString(stub.turns[2])).doesNotContain("entities").doesNotContain("\"entity\"")
        assertThat(answer.tools).containsExactly("list_assets:ok", "propose_update_asset:ok")
        // What the person reads is the core's text, never the model's: the tool's own, then the proposal's.
        assertThat(labels).containsExactly("A consultar: Ativos", "A preparar a proposta para si…")
    }

    @Test
    fun `a record the core already knows may be proposed without a lookup, and only that one`() {
        granted += "asset:edit"
        script(
            proposing("propose_update_asset", mapOf("assetId" to "SRV09", "criticality" to "low"), step = 1),
            proposing("propose_update_asset", mapOf("assetId" to "SRV10", "criticality" to "low"), step = 2),
            StubAiService.finalStep("Proponho a alteração.", kind = "guidance"),
        )
        val known = listOf(AssistantEntity("asset", SRV01_ID, "SRV09"))

        val answer = agent(inventory, providers = listOf(updates)).answer(request(), known) { labels += it } as AgentResult.Answered

        val card = answer.draft!!.proposedActions.single()
        assertThat(card.request!!.path).isEqualTo("/risk-assets/assets/$SRV01_ID")
        assertThat(answer.tools).containsExactly("propose_update_asset:ok", "propose_update_asset:invalid")
    }

    @Test
    fun `a record the model names without having looked it up is answered with the reason, and not proposed`() {
        granted += "asset:edit"
        script(
            proposing("propose_update_asset", mapOf("assetId" to SRV01_ID, "criticality" to "low"), step = 1),
            StubAiService.finalStep("Não consegui propor.", kind = "guidance"),
        )

        val answer = agent(inventory, providers = listOf(updates)).answered()

        assertThat(answer.draft!!.proposedActions).isEmpty()
        val note = results(stub.turns[1]).single()
        assertThat(note["status"]).isEqualTo("invalid")
        assertThat(facts(note).single()["value"] as String).contains("param 'assetId'").contains("look it up with a tool first")
        assertThat(json.writeValueAsString(stub.turns[1]["steps"])).doesNotContain("Result\":\"$SRV01_ID")
        assertThat(answer.tools).containsExactly("propose_update_asset:invalid")
    }

    @Test
    fun `an invalid param is reported by name with what it accepts, never its value, and a corrected call is recorded`() {
        granted += "asset:edit"
        script(
            StubAiService.toolStep("list_assets" to emptyMap()),
            proposing("propose_update_asset", mapOf("assetId" to "SRV01", "criticality" to "enormous"), step = 2),
            proposing("propose_update_asset", mapOf("assetId" to "SRV01", "criticality" to "high"), step = 3),
            final,
        )

        val answer = agent(inventory, providers = listOf(updates)).answered()

        val refusal = results(stub.turns[2]).last()
        assertThat(refusal["status"]).isEqualTo("invalid")
        assertThat(facts(refusal).single()["value"]).isEqualTo("param 'criticality' is not valid: expected one of: low, high")
        assertThat(answer.draft!!.proposedActions.single().params["criticality"]).isEqualTo("high")
        assertThat(answer.tools).containsExactly("list_assets:ok", "propose_update_asset:invalid", "propose_update_asset:ok")
    }

    @Test
    fun `propose calls count towards the tool calls of the turn`() {
        granted += "asset:edit"
        script(
            StubAiService.toolStep("list_assets" to emptyMap()),
            proposing("propose_update_asset", mapOf("assetId" to "SRV01", "criticality" to "low")),
            final,
        )

        val answer = agent(inventory, providers = listOf(updates), properties = AssistantAgentProperties(enabled = true, maxCallsPerTurn = 1)).answered()

        assertThat(answer.tools).containsExactly("list_assets:ok", "propose_update_asset:limit")
        assertThat(answer.draft!!.proposedActions).isEmpty()
    }

    @Test
    fun `an operation the caller may not confirm has no propose tool, and calling it is denied`() {
        script(proposing("propose_update_asset", mapOf("assetId" to "SRV01"), step = 1), StubAiService.finalStep("Não posso.", kind = "guidance"))

        val answer = agent(inventory, providers = listOf(updates)).answered()

        assertThat(tools(stub.turns.first()).map { it["name"] }).doesNotContain("propose_update_asset").contains("propose_create_asset")
        assertThat(results(stub.turns[1]).single()["status"]).isEqualTo("denied")
        assertThat(answer.tools).containsExactly("unknown:denied")
    }

    @Test
    fun `the propose tool has the action's param schema, and what the card can fill in is not required`() {
        granted += "asset:edit"

        agent(inventory, providers = listOf(updates)).answered()

        val tool = tools(stub.turns.single()).single { it["name"] == "propose_update_asset" }
        val schema = tool["parameters"] as Map<*, *>
        assertThat(schema["required"]).isEqualTo(listOf("assetId"))
        assertThat((schema["properties"] as Map<*, *>).keys).containsExactly("assetId", "criticality", "description")
        assertThat(((schema["properties"] as Map<*, *>)["criticality"] as Map<*, *>)["enum"]).isEqualTo(listOf("low", "high"))
        assertThat(tool["description"] as String).hasSizeLessThanOrEqualTo(500).contains("Changes an asset.")
    }

    @Test
    fun `tags in the final text are ignored once the model has propose tools`() {
        granted += "asset:create"
        val tagged = StubAiService.finalStep("Posso propor.", kind = "guidance").let { step ->
            val draft = step["draft"] as Map<*, *>
            step + ("draft" to draft + ("proposedActions" to listOf(
                mapOf("actionId" to "create-asset", "params" to mapOf("name" to "SRV09", "type" to "server", "criticality" to "low")),
            )))
        }
        script(tagged)

        assertThat(agent().answered().draft!!.proposedActions).isEmpty()
    }

    @Test
    fun `a second proposal of the same operation and subject replaces the first, and at most three are kept`() {
        script(
            proposing("propose_create_asset", mapOf("name" to "SRV01", "type" to "server", "criticality" to "low"), step = 1),
            proposing("propose_create_asset", mapOf("name" to "srv01", "type" to "server", "criticality" to "high"), step = 2),
            StubAiService.toolStep(
                *listOf("A", "B", "C").map { "propose_create_asset" to mapOf<String, Any?>("name" to "Servidor $it") }.toTypedArray(),
                step = 3, text = null, opaque = null,
            ),
            StubAiService.finalStep("Proponho dois ativos.", kind = "guidance"),
        )

        val answer = agent().answered()

        assertThat(answer.draft!!.proposedActions.map { it.params["name"] to it.params["criticality"] })
            .containsExactly("srv01" to "high", "Servidor A" to null, "Servidor B" to null)
        assertThat(answer.tools.last()).isEqualTo("propose_create_asset:invalid")
        assertThat(facts(results(stub.turns.last()).last()).single()["value"] as String).contains("at most 3 proposals")
    }

    @Test
    fun `the result of a proposal is not a section the answer may cite`() {
        script(
            proposing("propose_create_asset", mapOf("name" to "SRV01"), step = 1),
            StubAiService.finalStep("Proposto [org:proposal].", "org:proposal", kind = "organization"),
        )

        val answer = agent().run() as AgentResult.Answered

        assertThat(answer.draft).isNull()
        assertThat(answer.rejected).isNotNull()
    }

    @Test
    fun `flag off, or no tool the caller may use, leaves the AI Service alone`() {
        assertThat(agent(properties = AssistantAgentProperties()).run()).isEqualTo(AgentResult.NotUsed(fallback = false))
        granted.remove("asset:read")
        assertThat(agent().run()).isEqualTo(AgentResult.NotUsed(fallback = false))
        assertThat(agent(tools = emptyArray()).run()).isEqualTo(AgentResult.NotUsed(fallback = false))
        assertThat(stub.turns).isEmpty()
    }

    @Test
    fun `a service without tools falls back, and is not asked again for five minutes`() {
        listOf(404 to null, 422 to "tools_not_supported").forEach { (status, code) ->
            stub.turns.clear()
            stub.turn = { throw AiServiceUnavailableException(status, code) }
            val agent = agent()

            assertThat(agent.run()).isEqualTo(AgentResult.NotUsed(fallback = true))
            clock.advance(Duration.ofMinutes(4))
            assertThat(agent.run()).isEqualTo(AgentResult.NotUsed(fallback = true))
            assertThat(stub.turns).hasSize(1)
            clock.advance(Duration.ofMinutes(2))
            agent.run()
            assertThat(stub.turns).hasSize(2)
        }
    }

    @Test
    fun `any other failure of the first step is the AI being unavailable`() {
        listOf(503 to null, 422 to "invalid_request").forEach { (status, code) ->
            stub.turn = { throw AiServiceUnavailableException(status, code) }

            assertThrows<AiServiceUnavailableException> { agent().run() }
        }
    }

    @Test
    fun `a failure after the first step is the AI being unavailable, never a fallback`() {
        stub.turn = { body ->
            if (pastSteps(body).isEmpty()) StubAiService.toolStep("list_assets" to emptyMap())
            else throw AiServiceUnavailableException(404, null)
        }

        assertThrows<AiServiceUnavailableException> { agent().run() }
    }

    @Test
    fun `a 429 pauses the organization's next turn without a call`() {
        stub.turn = { throw AiServiceUnavailableException(429, "rate_limited", Duration.ofMinutes(1)) }
        val agent = agent()
        assertThrows<AiServiceUnavailableException> { agent.run() }

        val paused = assertThrows<AiServiceUnavailableException> { agent.run() }

        assertThat(paused.code).isEqualTo(AiServiceUnavailableException.TENANT_RATE_LIMITED)
        assertThat(stub.turns).hasSize(1)
    }

    @Test
    fun `an identical call in the same turn is served from the cache, a different one gets its own section`() {
        script(
            StubAiService.toolStep("list_assets" to mapOf("limit" to 1), "list_assets" to mapOf("limit" to 2), step = 1),
            StubAiService.toolStep("list_assets" to mapOf("limit" to 1, "junk" to true), step = 2),
            StubAiService.finalStep("Temos [org:list-assets] e [org:list-assets-2].", "org:list-assets", "org:list-assets-2"),
        )

        val answer = agent().answered()

        assertThat(assets.runs).containsExactly(mapOf("limit" to 1), mapOf("limit" to 2))
        assertThat(results(stub.turns.last()).map { it["sectionId"] })
            .containsExactly("org:list-assets", "org:list-assets-2", "org:list-assets")
        assertThat(answer.draft!!.organizationSources.map { it.label }).containsExactly("Ativos", "Ativos")
    }

    @Test
    fun `a tool section never takes the id of a context section`() {
        val tool = ScriptedTool("organization", "Ficha")
        script(StubAiService.toolStep("organization" to emptyMap()), StubAiService.finalStep("Saúde [org:organization].", "org:organization"))

        agent(tool).answered()

        assertThat(results(stub.turns[1]).single()["sectionId"]).isEqualTo("org:organization-2")
    }

    @Test
    fun `an invented citation is refused and the trace is kept`() {
        script(StubAiService.toolStep("list_assets" to emptyMap()), StubAiService.finalStep("Há riscos [org:risks].", "org:risks"))

        val answer = agent().answered()

        assertThat(answer.draft).isNull()
        assertThat(answer.rejected!!.reason).isEqualTo(AiDraftRejection.UNKNOWN_SOURCE)
        assertThat(answer.tools).containsExactly("list_assets:ok")
    }

    @Test
    fun `a step that breaks the contract is refused like a bad draft`() {
        stub.turn = { mapOf("kind" to "tool_calls") }

        val answer = agent().answered()

        assertThat(answer.rejected!!.reason).isEqualTo(AiDraftRejection.INVALID_FORMAT)
    }

    @Test
    fun `an argument that does not fit and a missing required one are invalid`() {
        val tool = ScriptedTool("get_asset", params = listOf(AssistantParamSpec("number", AssistantParamType.INTEGER, required = true)))
        script(
            StubAiService.toolStep("get_asset" to emptyMap(), "get_asset" to mapOf("number" to "três"), "get_asset" to mapOf("number" to null)),
            StubAiService.finalStep("Sem dados.", kind = "guidance"),
        )

        val answer = agent(tool).answered()

        assertThat(tool.runs).isEmpty()
        assertThat(results(stub.turns[1]).map { it["status"] }).containsExactly("invalid", "invalid", "invalid")
        assertThat(answer.tools).containsExactly("get_asset:invalid", "get_asset:invalid", "get_asset:invalid")
    }

    @Test
    fun `an absent argument written as text and a number written as text are understood`() {
        // Seen with a small model: criticality "null", limit "20".
        val tool = ScriptedTool(
            "get_asset",
            params = listOf(
                AssistantParamSpec("number", AssistantParamType.INTEGER, required = true),
                AssistantParamSpec("filter", AssistantParamType.STRING),
                AssistantParamSpec("other", AssistantParamType.STRING),
            ),
        )
        script(
            StubAiService.toolStep("get_asset" to mapOf("number" to " 20 ", "filter" to "null", "other" to "")),
            StubAiService.finalStep("Sem dados.", kind = "guidance"),
        )

        agent(tool).answered()

        assertThat(tool.runs).containsExactly(mapOf("number" to 20))
    }

    @Test
    fun `an optional argument that does not fit is invalid, not silently ignored`() {
        script(StubAiService.toolStep("list_assets" to mapOf("criticality" to "hgih")), StubAiService.finalStep("Sem dados.", kind = "guidance"))

        agent().answered()

        assertThat(assets.runs).isEmpty()
        assertThat(results(stub.turns[1]).single()["status"]).isEqualTo("invalid")
    }

    @Test
    fun `nothing is not_found and a tool that throws is an error, with nothing of the message`() {
        val empty = ScriptedTool("empty_one", answer = { null })
        val blank = ScriptedTool("blank_one", answer = { AssistantToolResult(listOf(AssistantFact(" ", ""))) })
        val broken = ScriptedTool("broken_one", answer = { error("segredo do ativo") })
        script(
            StubAiService.toolStep("empty_one" to emptyMap(), "blank_one" to emptyMap(), "broken_one" to emptyMap()),
            StubAiService.finalStep("Sem dados.", kind = "guidance"),
        )

        val answer = agent(empty, blank, broken).answered()

        assertThat(results(stub.turns[1]).map { it["status"] }).containsExactly("not_found", "not_found", "error")
        assertThat(json.writeValueAsString(stub.turns[1])).doesNotContain("segredo")
        assertThat(answer.tools).containsExactly("empty_one:not_found", "blank_one:not_found", "broken_one:error")
    }

    @Test
    fun `the fourth model call is final only, and a model that still asks is refused`() {
        stub.turn = { body -> StubAiService.toolStep("list_assets" to mapOf("limit" to pastSteps(body).size + 1), step = pastSteps(body).size + 1) }

        val answer = agent().answered()

        assertThat(stub.turns.map { it["finalOnly"] }).containsExactly(false, false, false, true)
        assertThat(assets.runs).hasSize(3)
        assertThat(answer.rejected!!.reason).isEqualTo(AiDraftRejection.INVALID_FORMAT)
        assertThat(answer.steps).isEqualTo(4)
    }

    @Test
    fun `fewer model calls can be configured`() {
        script(StubAiService.toolStep("list_assets" to emptyMap()), final)

        agent(properties = AssistantAgentProperties(enabled = true, maxSteps = 2)).answered()

        assertThat(stub.turns.map { it["finalOnly"] }).containsExactly(false, true)
    }

    @Test
    fun `calls over the limit of a step or of the turn are answered with limit and not run`() {
        fun calls(step: Int, from: Int) = StubAiService.toolStep(
            *(from until from + 4).map { "list_assets" to mapOf<String, Any?>("limit" to it) }.toTypedArray(), step = step,
        )
        script(calls(1, 1), calls(2, 5), final)

        val answer = agent(properties = AssistantAgentProperties(enabled = true, maxCallsPerStep = 3, maxCallsPerTurn = 5)).answered()

        assertThat(assets.runs.map { it["limit"] }).containsExactly(1, 2, 3, 5, 6)
        assertThat(results(stub.turns.last()).map { it["status"] })
            .containsExactly("ok", "ok", "ok", "limit", "ok", "ok", "limit", "limit")
        assertThat(answer.tools.count { it == "list_assets:limit" }).isEqualTo(3)
    }

    @Test
    fun `the timeout of each call is what is left of the deadline, and little time left forces the answer`() {
        stub.turn = { body ->
            if (pastSteps(body).isEmpty()) {
                clock.advance(Duration.ofSeconds(75))
                StubAiService.toolStep("list_assets" to emptyMap())
            } else {
                final
            }
        }

        agent().answered()

        assertThat(stub.turns.map { it["timeoutSeconds"] }).containsExactly(90, 15)
        assertThat(stub.turns.map { it["finalOnly"] }).containsExactly(false, true)
    }

    @Test
    fun `a long deadline never asks for more than 120 seconds`() {
        agent(properties = AssistantAgentProperties(enabled = true, deadline = Duration.ofMinutes(5))).answered()

        assertThat(stub.turns.single()["timeoutSeconds"]).isEqualTo(120)
    }

    @Test
    fun `a deadline already spent makes no further call`() {
        stub.turn = {
            clock.advance(Duration.ofSeconds(101))
            StubAiService.toolStep("list_assets" to emptyMap())
        }

        assertThrows<AiServiceUnavailableException> { agent().run() }
        assertThat(stub.turns).hasSize(1)
    }

    @Test
    fun `a tool that runs past the deadline ends the turn as the AI being unavailable, with no further model call`() {
        // A tool runs on the request thread and cannot be interrupted: the turn notices when it comes back.
        assets.answer = {
            clock.advance(Duration.ofSeconds(101))
            AssistantToolResult(listOf(AssistantFact("Total", "3")))
        }
        script(StubAiService.toolStep("list_assets" to emptyMap()), final)

        assertThrows<AiServiceUnavailableException> { agent().run() }
        assertThat(stub.turns).hasSize(1)
    }

    @Test
    fun `facts are cut, then personal data in them is redacted`() {
        assets.answer = {
            AssistantToolResult(
                listOf(AssistantFact("Contacto", "ana@empresa.pt e Rui Silva"), AssistantFact("L".repeat(200), "v".repeat(500))) +
                    (1..40).map { AssistantFact("Item $it", "x") },
            )
        }
        script(StubAiService.toolStep("list_assets" to emptyMap()), final)

        agent().answered(personal = setOf("Rui Silva"))

        val facts = facts(results(stub.turns[1]).single())
        assertThat(facts).hasSize(30)
        assertThat(facts[0]["label"]).isEqualTo("Contacto")
        assertThat(facts[0]["value"] as String).doesNotContain("ana@empresa.pt").doesNotContain("Rui Silva")
        assertThat(facts[1]["label"] as String).hasSize(120)
        assertThat(facts[1]["value"] as String).hasSize(300)
    }

    @Test
    fun `results past the turn's budget are cut and the answer is forced`() {
        assets.answer = { AssistantToolResult((1..30).map { AssistantFact("Facto $it", "ç".repeat(300)) }) }
        val calls = (1..4).map { "list_assets" to mapOf<String, Any?>("limit" to it) }
        script(StubAiService.toolStep(*calls.toTypedArray()), final)

        agent().answered()

        val sent = stub.turns[1]
        assertThat(json.writeValueAsBytes(sent["steps"]).size).isLessThan(70 * 1024)
        assertThat(sent["finalOnly"]).isEqualTo(true)
        assertThat(results(sent).map { facts(it).size }.last()).isLessThan(30)
    }

    @Test
    fun `a request that would pass 256 KiB loses results and is forced to answer`() {
        // Arguments are echoed as the model wrote them: huge ones must not push the request over the service's limit.
        script(StubAiService.toolStep("list_assets" to mapOf("junk" to "j".repeat(300_000))), StubAiService.finalStep("Sem dados.", kind = "guidance"))

        agent().answered()

        val sent = stub.turns[1]
        assertThat(json.writeValueAsBytes(sent).size).isLessThanOrEqualTo(DefaultAiGateway.MAX_BODY_BYTES)
        assertThat(pastSteps(sent)).isEmpty()
        assertThat(sent["finalOnly"]).isEqualTo(true)
    }

    @Test
    fun `proposed actions of the final answer are validated like any answer's`() {
        stub.turn = {
            val step = StubAiService.finalStep("Pode registar.", kind = "conversation")
            step + ("draft" to (step["draft"] as Map<*, *>) + ("proposedActions" to listOf(mapOf("actionId" to "invented", "params" to emptyMap<String, Any>()))))
        }

        assertThat(agent().answered().draft!!.proposedActions).isEmpty()
    }
}

private object NoAuditTools : AuditTrail {
    override fun record(action: String, entityType: String, entityId: String, details: Map<String, Any?>, provenance: AiProvenance?) = error("not used")
}
