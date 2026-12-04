package pt.alinha.core.identity.internal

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
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import pt.alinha.core.access.internal.AccessWebConfig
import pt.alinha.core.access.internal.RequiresPermissionInterceptor
import pt.alinha.core.access.internal.RolePermissionRegistry
import pt.alinha.core.access.internal.SecurityConfig
import pt.alinha.core.identity.DisplayName
import pt.alinha.core.identity.DisplayNameKind
import pt.alinha.core.identity.UserDirectory
import pt.alinha.core.registry.PluginRegistry
import pt.alinha.core.tenant.TenantContext
import pt.alinha.core.tenant.internal.ASSIGNED_TENANTS_CLAIM
import pt.alinha.core.tenant.internal.IDENTITY_RETRY_AFTER
import pt.alinha.core.tenant.internal.IDENTITY_UNAVAILABLE
import pt.alinha.core.tenant.internal.JwtTenantContext
import pt.alinha.core.tenant.internal.RegistrationProblem
import pt.alinha.core.tenant.internal.TENANT_CLAIM
import pt.alinha.core.tenant.internal.TENANT_HEADER
import pt.alinha.core.tenant.internal.TenantResolutionInterceptor
import pt.alinha.core.tenant.internal.TenantWebConfig
import java.util.UUID

private val ORG = UUID.fromString("00000000-0000-0000-0000-00000000000b")
private const val PATH = "/api/users/names"
private const val DOWN = "keycloak-down"

/** `POST /api/users/names`: every role of an organization (`user:read`), tenant from the token, validated input. */
@SpringBootTest(
    classes = [UserNamesWebTestApplication::class],
    properties = [
        "spring.security.oauth2.resourceserver.jwt.issuer-uri=https://keycloak.test/realms/alinha",
        "spring.security.oauth2.resourceserver.jwt.audiences=alinha-api",
        "spring.autoconfigure.exclude=" +
            "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration," +
            "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration",
    ],
)
@AutoConfigureMockMvc
class UserNamesWebTest {
    @Autowired
    private lateinit var mockMvc: MockMvc

    private fun names(role: String, body: String, tenantHeader: Boolean = false) = mockMvc.post(PATH) {
        header("Authorization", "Bearer $role")
        if (tenantHeader) header(TENANT_HEADER, ORG.toString())
        contentType = MediaType.APPLICATION_JSON
        content = body
    }

    @Test
    fun `every role of the organization reads names, resolved in the token's organization`() {
        for (role in listOf("responsible", "analyst")) {
            names(role, """{"subjects":["ana","system"]}""").andExpect {
                status { isOk() }
                jsonPath("$.names.ana.name") { value("$ORG:ana") } // fake names people after the tenant it ran as
                jsonPath("$.names.ana.kind") { value("person") }
                jsonPath("$.names.system.name") { value("Sistema") }
                jsonPath("$.names.system.kind") { value("system") }
            }
        }
    }

    @Test
    fun `a consultant reads names in a chosen assigned organization`() {
        names("consultant", """{"subjects":["ana"]}""", tenantHeader = true).andExpect {
            status { isOk() }
            jsonPath("$.names.ana.name") { value("$ORG:ana") }
        }
    }

    @Test
    fun `an empty list answers no names`() {
        names("responsible", """{"subjects":[]}""").andExpect {
            status { isOk() }
            jsonPath("$.names") { isEmpty() }
        }
    }

    @Test
    fun `more than the maximum is a bad request`() {
        val subjects = (0..UserDirectory.MAX_SUBJECTS).joinToString(",") { "\"s$it\"" }
        names("responsible", """{"subjects":[$subjects]}""").andExpect {
            status { isBadRequest() }
            content { contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON) }
            jsonPath("$.code") { value("VALIDATION_FAILED") }
        }
    }

    @Test
    fun `a blank, null or too long subject is a bad request`() {
        for (subject in listOf("\" \"", "null", "\"${"x".repeat(256)}\"")) {
            names("responsible", """{"subjects":[$subject]}""").andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value("VALIDATION_FAILED") }
            }
        }
    }

    @Test
    fun `a missing list or an unreadable body is a bad request`() {
        names("responsible", "{}").andExpect { status { isBadRequest() } }
        names("responsible", "not json").andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("VALIDATION_FAILED") }
        }
    }

    @Test
    fun `the identity provider being down is a 503 problem with Retry-After`() {
        names("responsible", """{"subjects":["$DOWN"]}""").andExpect {
            status { isServiceUnavailable() }
            content { contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON) }
            jsonPath("$.code") { value("IDENTITY_UNAVAILABLE") }
            header { exists("Retry-After") }
        }
    }

    @Test
    fun `a registrant has no organization and is denied`() {
        names("registrant", """{"subjects":["ana"]}""").andExpect { status { isForbidden() } }
    }

    @Test
    fun `no token is unauthorized`() {
        mockMvc.post(PATH) {
            contentType = MediaType.APPLICATION_JSON
            content = """{"subjects":["ana"]}"""
        }.andExpect { status { isUnauthorized() } }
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
    UserNamesController::class,
)
class UserNamesWebTestApplication {
    /** The token value names the role; client users belong to ORG, the consultant is assigned ORG. */
    @Bean
    @Primary
    fun testJwtDecoder(): JwtDecoder = JwtDecoder { token ->
        val builder = Jwt.withTokenValue(token)
            .header("alg", "none")
            .subject("user-1")
            .claim("realm_access", mapOf("roles" to listOf(token)))
        when (token) {
            "consultant" -> builder.claim(ASSIGNED_TENANTS_CLAIM, listOf(ORG.toString()))
            "registrant" -> Unit
            else -> builder.claim(TENANT_CLAIM, ORG.toString())
        }
        builder.build()
    }

    /** Names each person after the tenant it ran as (proves the tenant comes from the token); [DOWN] fails. */
    @Bean
    fun fakeDirectory(tenants: TenantContext): UserDirectory = object : UserDirectory {
        override fun names(subjects: Collection<String>): Map<String, DisplayName> {
            if (DOWN in subjects) {
                throw RegistrationProblem(
                    HttpStatus.SERVICE_UNAVAILABLE, "Identity provider unavailable", IDENTITY_UNAVAILABLE, IDENTITY_RETRY_AFTER,
                )
            }
            return subjects.associateWith {
                if (it == "system") DisplayName("Sistema", DisplayNameKind.SYSTEM)
                else DisplayName("${tenants.current().value}:$it", DisplayNameKind.PERSON)
            }
        }
    }
}
