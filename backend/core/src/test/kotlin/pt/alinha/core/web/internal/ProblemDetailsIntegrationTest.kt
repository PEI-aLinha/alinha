package pt.alinha.core.web.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ProblemDetail
import org.springframework.security.oauth2.jwt.BadJwtException
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.ServerWebInputException
import pt.alinha.core.access.RequiresPermission
import pt.alinha.core.access.internal.AccessWebConfig
import pt.alinha.core.access.internal.RequiresPermissionInterceptor
import pt.alinha.core.access.internal.RolePermissionRegistry
import pt.alinha.core.access.internal.SecurityConfig
import pt.alinha.core.contracts.ProblemSchema
import pt.alinha.core.registry.PluginRegistry
import pt.alinha.core.tenant.TenantContext
import pt.alinha.core.tenant.internal.JwtTenantContext
import pt.alinha.core.tenant.internal.RegistrationProblem
import pt.alinha.core.tenant.internal.TenantResolutionInterceptor
import pt.alinha.core.tenant.internal.TenantWebConfig
import pt.alinha.pluginapi.AlinhaPlugin
import pt.alinha.pluginapi.PluginKind
import pt.alinha.pluginapi.PluginManifest
import java.time.Duration

private const val ORG_A = "00000000-0000-0000-0000-00000000000a"
private const val ORG_B = "00000000-0000-0000-0000-00000000000b"
private const val INVALID_TOKEN = "invalid"
private const val TENANT_HEADER = "X-Alinha-Tenant"

/** Every error the core answers itself is RFC 9457 Problem Details matching `Problem` in alinha.yaml (#219). */
@SpringBootTest(
    classes = [ProblemDetailsTestApplication::class],
    properties = [
        "spring.security.oauth2.resourceserver.jwt.issuer-uri=https://keycloak.test/realms/alinha",
        "spring.security.oauth2.resourceserver.jwt.audiences=alinha-api",
        "spring.web.resources.add-mappings=false",
        "spring.autoconfigure.exclude=" +
            "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration," +
            "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration",
    ],
)
@AutoConfigureMockMvc
class ProblemDetailsIntegrationTest {
    @Autowired
    private lateinit var mockMvc: MockMvc

    private fun call(token: String?, path: String = "/fixture/tenant", tenant: String? = null) = mockMvc.get(path) {
        token?.let { header("Authorization", "Bearer $it") }
        tenant?.let { header(TENANT_HEADER, it) }
    }

    /** Status, media type, `type`, `code` and `detail`, and the whole body against the contract's `Problem`. */
    private fun ResultActionsDsl.isProblem(status: HttpStatus, code: String, detail: String): ResultActionsDsl {
        andExpect {
            status { isEqualTo(status.value()) }
            content { contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON) }
            jsonPath("$.type") { value("about:blank") }
            jsonPath("$.title") { value(status.reasonPhrase) }
            jsonPath("$.status") { value(status.value()) }
            jsonPath("$.code") { value(code) }
            jsonPath("$.detail") { value(detail) }
        }
        assertThat(ProblemSchema.violations(andReturn().response.contentAsString)).isEmpty()
        return this
    }

    @Test
    fun `a request without a token is 401 UNAUTHENTICATED`() {
        call(null).isProblem(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", SESSION_ENDED)
            .andExpect { header { exists("WWW-Authenticate") } }
    }

    @Test
    fun `an invalid token is 401 UNAUTHENTICATED`() {
        call(INVALID_TOKEN).isProblem(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", SESSION_ENDED)
    }

    @Test
    fun `a missing permission is 403 FORBIDDEN`() {
        call("intruder").isProblem(HttpStatus.FORBIDDEN, "FORBIDDEN", "Não tem permissão para fazer isto.")
    }

    @Test
    fun `a client choosing another organization is 403 TENANT_FORBIDDEN`() {
        call("responsible", tenant = ORG_B)
            .isProblem(HttpStatus.FORBIDDEN, "TENANT_FORBIDDEN", "Não tem acesso a esta organização.")
    }

    @Test
    fun `a consultant choosing an organization not assigned is 403 TENANT_FORBIDDEN`() {
        call("consultant", tenant = ORG_B)
            .isProblem(HttpStatus.FORBIDDEN, "TENANT_FORBIDDEN", "Não tem acesso a esta organização.")
    }

    @Test
    fun `a malformed tenant header is 400 INVALID_TENANT_HEADER`() {
        call("consultant", tenant = "not-a-uuid").isProblem(
            HttpStatus.BAD_REQUEST, "INVALID_TENANT_HEADER",
            "A organização escolhida não é válida. Escolha-a de novo na lista.",
        )
    }

    @Test
    fun `a consultant without a chosen organization is 400 INVALID_TENANT_HEADER`() {
        call("consultant").isProblem(
            HttpStatus.BAD_REQUEST, "INVALID_TENANT_HEADER", "Escolha primeiro a organização com que quer trabalhar.",
        )
    }

    @Test
    fun `an error without a code or message gets both from its status, in Portuguese`() {
        call("responsible", path = "/fixture/conflict").isProblem(
            HttpStatus.CONFLICT, "CONFLICT",
            "Estes dados foram alterados entretanto. Atualize a página e tente de novo.",
        )
    }

    @Test
    fun `an application's own 4xx message is kept`() {
        call("responsible", path = "/fixture/missing")
            .isProblem(HttpStatus.NOT_FOUND, "NOT_FOUND", "Avaliação não encontrada.")
    }

    @Test
    fun `a 5xx message is not shown`() {
        call("responsible", path = "/fixture/broken").isProblem(
            HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE",
            "O serviço está com dificuldades. Tente de novo dentro de alguns minutos.",
        )
    }

    @Test
    fun `a Spring exception's English message is replaced`() {
        call("responsible", path = "/fixture/input").isProblem(HttpStatus.BAD_REQUEST, "BAD_REQUEST", INVALID_REQUEST)
    }

    @Test
    fun `an unreadable body is 400 BAD_REQUEST`() {
        mockMvc.post("/fixture/echo") {
            header("Authorization", "Bearer responsible")
            contentType = MediaType.APPLICATION_JSON
            content = "{not json"
        }.isProblem(HttpStatus.BAD_REQUEST, "BAD_REQUEST", INVALID_REQUEST)
    }

    @Test
    fun `a wrong method is 405 and keeps Allow`() {
        mockMvc.delete("/fixture/echo") { header("Authorization", "Bearer responsible") }
            .isProblem(
                HttpStatus.METHOD_NOT_ALLOWED, "METHOD_NOT_ALLOWED",
                "Ocorreu um erro inesperado. Tente de novo.",
            )
            .andExpect { header { string("Allow", "POST") } }
    }

    @Test
    fun `an unknown path is 404 NOT_FOUND`() {
        call("responsible", path = "/nowhere")
            .isProblem(HttpStatus.NOT_FOUND, "NOT_FOUND", "Não encontrámos o que procura. Pode ter sido apagado.")
    }

    @Test
    fun `a core problem keeps its code and Retry-After`() {
        call("responsible", path = "/fixture/busy")
            .isProblem(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REGISTRATIONS", "Tente mais tarde.")
            .andExpect { header { string("Retry-After", "30") } }
    }

    @Test
    fun `a plugin's own advice wins and its body gets the contract type`() {
        call("responsible", path = "/plugin/conflict")
            .isProblem(HttpStatus.CONFLICT, "PLUGIN_CONFLICT", "Mensagem do plugin.")
    }

    private companion object {
        const val SESSION_ENDED = "A sua sessão terminou. Entre novamente para continuar."
        const val INVALID_REQUEST = "Alguns dados não estão corretos. Reveja-os e tente de novo."
    }
}

@SpringBootConfiguration
@EnableAutoConfiguration
@Import(
    SecurityConfig::class,
    AccessWebConfig::class,
    RequiresPermissionInterceptor::class,
    RolePermissionRegistry::class,
    PluginRegistry::class,
    TenantWebConfig::class,
    TenantResolutionInterceptor::class,
    JwtTenantContext::class,
    ProblemWebConfig::class,
    ProblemContractAdvice::class,
    ProblemFixtureController::class,
    PluginFixtureController::class,
    PluginFixtureProblems::class,
)
class ProblemDetailsTestApplication {
    /** The token value names the role; client users belong to ORG_A, the consultant is assigned ORG_A only. */
    @Bean
    @Primary
    fun testJwtDecoder(): JwtDecoder = JwtDecoder { token ->
        if (token == INVALID_TOKEN) throw BadJwtException("invalid token")
        val builder = Jwt.withTokenValue(token)
            .header("alg", "none")
            .subject("user-1")
            .claim("realm_access", mapOf("roles" to listOf(token)))
        if (token == "consultant") builder.claim("tenants", listOf(ORG_A)) else builder.claim("tenant_id", ORG_A)
        builder.build()
    }

    @Bean
    fun fixturePlugin(): AlinhaPlugin = object : AlinhaPlugin {
        override val manifest = PluginManifest(
            id = "fixture",
            name = "Fixture",
            kind = PluginKind.FEATURE,
            version = "1.0.0",
            permissions = setOf("assessment:read"),
            rolePermissions = mapOf(
                "consultant" to setOf("assessment:read"),
                "responsible" to setOf("assessment:read"),
            ),
        )
    }
}

@RestController
@RequiresPermission("assessment")
@RequestMapping("/fixture")
class ProblemFixtureController(private val tenants: TenantContext) {
    @GetMapping("/tenant")
    fun tenant() = tenants.current().value.toString()

    @GetMapping("/conflict")
    fun conflict(): String = throw ResponseStatusException(HttpStatus.CONFLICT)

    @GetMapping("/missing")
    fun missing(): String = throw ResponseStatusException(HttpStatus.NOT_FOUND, "Avaliação não encontrada.")

    @GetMapping("/broken")
    fun broken(): String = throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "pool exhausted")

    @GetMapping("/input")
    fun input(): String = throw ServerWebInputException("Failed to read HTTP message")

    @PostMapping("/echo")
    fun echo(@RequestBody body: Map<String, String>) = body

    @GetMapping("/busy")
    fun busy(): String = throw RegistrationProblem(
        HttpStatus.TOO_MANY_REQUESTS, "Tente mais tarde.", "TOO_MANY_REGISTRATIONS", Duration.ofSeconds(30),
    )
}

/** Stands for a plugin controller with its own scoped advice, as every plugin has. */
@RestController
@RequiresPermission("assessment")
@RequestMapping("/plugin")
class PluginFixtureController {
    @GetMapping("/conflict")
    fun conflict(): String = throw ResponseStatusException(HttpStatus.CONFLICT)
}

@RestControllerAdvice(assignableTypes = [PluginFixtureController::class])
class PluginFixtureProblems {
    @ExceptionHandler
    fun conflict(e: ResponseStatusException): ProblemDetail =
        ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "Mensagem do plugin.")
            .apply { setProperty("code", "PLUGIN_CONFLICT") }
}
