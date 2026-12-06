package pt.alinha.core.tenant.internal

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.not
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.test.json.JsonCompareMode
import org.springframework.test.web.client.ExpectedCount
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers.content
import org.springframework.test.web.client.match.MockRestRequestMatchers.header
import org.springframework.test.web.client.match.MockRestRequestMatchers.method
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withNoContent
import org.springframework.test.web.client.response.MockRestResponseCreators.withResourceNotFound
import org.springframework.test.web.client.response.MockRestResponseCreators.withServerError
import org.springframework.test.web.client.response.MockRestResponseCreators.withStatus
import org.springframework.test.web.client.response.MockRestResponseCreators.withUnauthorizedRequest
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientException
import pt.alinha.pluginapi.TenantId
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

class KeycloakIdentityDirectoryTest {
    private val builder = RestClient.builder()
    private val server = MockRestServiceServer.bindTo(builder).build()
    private val directory = KeycloakIdentityDirectory(
        IdentityProperties(baseUrl = "http://kc", clientSecret = "s3cret"),
        builder,
    )

    private val subject = "8d0c1f4e-0000-4000-8000-000000000001"
    private val tenant = TenantId(UUID.fromString("33333333-3333-4333-8333-333333333333"))
    private val users = "http://kc/admin/realms/alinha/users/$subject"
    private val user = """{"id":"$subject","username":"nova@empresa.pt","email":"nova@empresa.pt","attributes":{"locale":["pt"]}}"""
    private val defaultRoles = """{"id":"r-default","name":"default-roles-alinha","composite":true}"""
    private val responsible = """{"id":"r-resp","name":"responsible"}"""

    private fun expectToken() {
        server.expect(requestTo("http://kc/realms/alinha/protocol/openid-connect/token"))
            .andExpect(method(HttpMethod.POST))
            .andExpect(content().formDataContains(mapOf("grant_type" to "client_credentials", "client_id" to "alinha-provisioner", "client_secret" to "s3cret")))
            .andRespond(withSuccess("""{"access_token":"tok","expires_in":300}""", MediaType.APPLICATION_JSON))
    }

    private fun expectGet(uri: String, body: String) {
        server.expect(requestTo(uri)).andExpect(method(HttpMethod.GET))
            .andExpect(header("Authorization", "Bearer tok"))
            .andRespond(withSuccess(body, MediaType.APPLICATION_JSON))
    }

    @Test
    fun `assigns the tenant, maps responsible and removes only registrant from the default roles`() {
        expectToken()
        expectGet(users, user)
        server.expect(requestTo(users)).andExpect(method(HttpMethod.PUT))
            // the whole representation goes back, existing attributes kept
            .andExpect(content().json("""{"username":"nova@empresa.pt","attributes":{"locale":["pt"],"tenant_id":["${tenant.value}"]}}"""))
            .andRespond(withNoContent())
        expectGet("$users/role-mappings/realm", "[$defaultRoles]")
        expectGet("$users/role-mappings/realm/available", """[$responsible,{"id":"r-cons","name":"consultant"}]""")
        expectGet(
            "$users/role-mappings/realm/composite",
            """[$defaultRoles,{"id":"r-reg","name":"registrant"},{"id":"r-off","name":"offline_access"},{"id":"r-uma","name":"uma_authorization"}]""",
        )
        // offline_access and uma_authorization are mapped directly before the composite goes, so offline sessions survive
        server.expect(requestTo("$users/role-mappings/realm")).andExpect(method(HttpMethod.POST))
            .andExpect(
                content().json(
                    """[{"id":"r-resp","name":"responsible"},{"id":"r-off","name":"offline_access"},{"id":"r-uma","name":"uma_authorization"}]""",
                    JsonCompareMode.STRICT,
                ),
            )
            .andRespond(withNoContent())
        server.expect(requestTo("$users/role-mappings/realm")).andExpect(method(HttpMethod.DELETE))
            .andExpect(content().json("""[{"id":"r-default","name":"default-roles-alinha"}]"""))
            .andRespond(withNoContent())

        directory.assignTenant(subject, tenant)

        server.verify()
    }

    @Test
    fun `revoke restores registrant first and removes the tenant last`() {
        expectToken()
        expectGet(users, """{"id":"$subject","attributes":{"tenant_id":["${tenant.value}"]}}""")
        expectGet("$users/role-mappings/realm/available", "[$defaultRoles]")
        server.expect(requestTo("$users/role-mappings/realm")).andExpect(method(HttpMethod.POST))
            .andExpect(content().json("""[{"id":"r-default","name":"default-roles-alinha"}]""", JsonCompareMode.STRICT))
            .andRespond(withNoContent())
        expectGet("$users/role-mappings/realm", "[$responsible]")
        server.expect(requestTo("$users/role-mappings/realm")).andExpect(method(HttpMethod.DELETE))
            .andExpect(content().json("[$responsible]"))
            .andRespond(withNoContent())
        server.expect(requestTo(users)).andExpect(method(HttpMethod.PUT))
            .andExpect(content().string(not(containsString("tenant_id"))))
            .andRespond(withNoContent())

        directory.revokeTenant(subject, tenant)

        server.verify()
    }

    @Test
    fun `a revoke that fails halfway keeps the tenant attribute for a retry`() {
        expectToken()
        expectGet(users, """{"id":"$subject","attributes":{"tenant_id":["${tenant.value}"]}}""")
        expectGet("$users/role-mappings/realm/available", "[$defaultRoles]")
        server.expect(requestTo("$users/role-mappings/realm")).andExpect(method(HttpMethod.POST)).andRespond(withNoContent())
        expectGet("$users/role-mappings/realm", "[$responsible]")
        server.expect(requestTo("$users/role-mappings/realm")).andExpect(method(HttpMethod.DELETE)).andRespond(withServerError())

        assertThrows<RestClientException> { directory.revokeTenant(subject, tenant) }

        server.verify() // the PUT that removes tenant_id never happened
    }

    @Test
    fun `revoke leaves an account that now holds another tenant untouched`() {
        expectToken()
        expectGet(users, """{"id":"$subject","attributes":{"tenant_id":["${UUID.randomUUID()}"]}}""")

        directory.revokeTenant(subject, tenant)

        server.verify() // no PUT and no role change
    }

    @Test
    fun `reuses the service-account token until shortly before it expires`() {
        expectToken()
        expectGet(users, """{"id":"$subject","attributes":{}}""")
        expectGet(users, """{"id":"$subject","attributes":{}}""")

        directory.revokeTenant(subject, tenant)
        directory.revokeTenant(subject, tenant)

        server.verify() // a single token request
    }

    @Test
    fun `fails when the realm has no responsible role`() {
        expectToken()
        expectGet(users, user)
        server.expect(requestTo(users)).andExpect(method(HttpMethod.PUT)).andRespond(withNoContent())
        expectGet("$users/role-mappings/realm", "[$defaultRoles]")
        expectGet("$users/role-mappings/realm/available", "[]")

        assertThrows<IllegalStateException> { directory.assignTenant(subject, tenant) }
    }

    @Test
    fun `an identity provider error propagates`() {
        expectToken()
        server.expect(requestTo(users)).andRespond(withServerError())

        assertThrows<RestClientException> { directory.assignTenant(subject, tenant) }
    }

    @Test
    fun `refuses to run without a client secret`() {
        val unconfigured = KeycloakIdentityDirectory(IdentityProperties(baseUrl = "http://kc"), RestClient.builder())

        assertThrows<IllegalStateException> { unconfigured.assignTenant(subject, tenant) }
    }

    @Test
    fun `an assignment that takes too long stops before the next call`() {
        // Each reading of the clock moves it 4 s forward, so the 10 s budget runs out after a couple of calls.
        val slowClock = object : Clock() {
            private var now = Instant.parse("2026-11-16T10:00:00Z")
            override fun instant(): Instant = now.also { now = now.plusSeconds(4) }
            override fun getZone(): ZoneId = ZoneOffset.UTC
            override fun withZone(zone: ZoneId?): Clock = this
        }
        val slowBuilder = RestClient.builder()
        val slowServer = MockRestServiceServer.bindTo(slowBuilder).ignoreExpectOrder(true).build()
        slowServer.expect(ExpectedCount.between(0, 1), requestTo("http://kc/realms/alinha/protocol/openid-connect/token"))
            .andRespond(withSuccess("""{"access_token":"tok","expires_in":300}""", MediaType.APPLICATION_JSON))
        slowServer.expect(ExpectedCount.between(0, 1), requestTo(users)).andExpect(method(HttpMethod.GET))
            .andRespond(withSuccess(user, MediaType.APPLICATION_JSON))
        slowServer.expect(ExpectedCount.between(0, 1), requestTo(users)).andExpect(method(HttpMethod.PUT))
            .andRespond(withNoContent())
        val slow = KeycloakIdentityDirectory(IdentityProperties(baseUrl = "http://kc", clientSecret = "s3cret"), slowBuilder, slowClock)

        val error = assertThrows<IllegalStateException> { slow.assignTenant(subject, tenant) }

        assertThat(error.message).contains("exceeded")
    }

    @Test
    fun `the deadline is checked between reading and writing the account`() {
        // Each HTTP call is one step, so the worst case stays the budget plus one call (connect + read timeouts).
        val clock = object : Clock() {
            var now: Instant = Instant.parse("2026-11-16T10:00:00Z")
            override fun instant(): Instant = now
            override fun getZone(): ZoneId = ZoneOffset.UTC
            override fun withZone(zone: ZoneId?): Clock = this
        }
        val slowBuilder = RestClient.builder()
        val slowServer = MockRestServiceServer.bindTo(slowBuilder).build()
        slowServer.expect(requestTo("http://kc/realms/alinha/protocol/openid-connect/token"))
            .andRespond(withSuccess("""{"access_token":"tok","expires_in":300}""", MediaType.APPLICATION_JSON))
        slowServer.expect(requestTo(users)).andExpect(method(HttpMethod.GET))
            .andRespond { request ->
                clock.now = clock.now.plusSeconds(11) // the read used up the 10 s budget
                withSuccess(user, MediaType.APPLICATION_JSON).createResponse(request)
            }
        slowServer.expect(ExpectedCount.never(), requestTo(users)).andExpect(method(HttpMethod.PUT))
        val slow = KeycloakIdentityDirectory(IdentityProperties(baseUrl = "http://kc", clientSecret = "s3cret"), slowBuilder, clock)

        val error = assertThrows<IllegalStateException> { slow.assignTenant(subject, tenant) }

        assertThat(error.message).contains("exceeded")
        slowServer.verify()
    }

    @Test
    fun `an undo that takes too long stops before the next call`() {
        // Each reading of the clock moves it 2 s forward, so the 5 s budget runs out after a couple of calls.
        val slowClock = object : Clock() {
            private var now = Instant.parse("2026-11-16T10:00:00Z")
            override fun instant(): Instant = now.also { now = now.plusSeconds(2) }
            override fun getZone(): ZoneId = ZoneOffset.UTC
            override fun withZone(zone: ZoneId?): Clock = this
        }
        val slowBuilder = RestClient.builder()
        val slowServer = MockRestServiceServer.bindTo(slowBuilder).ignoreExpectOrder(true).build()
        slowServer.expect(ExpectedCount.between(0, 1), requestTo("http://kc/realms/alinha/protocol/openid-connect/token"))
            .andRespond(withSuccess("""{"access_token":"tok","expires_in":300}""", MediaType.APPLICATION_JSON))
        slowServer.expect(ExpectedCount.between(0, 1), requestTo(users)).andExpect(method(HttpMethod.GET))
            .andRespond(withSuccess("""{"id":"$subject","attributes":{"tenant_id":["${tenant.value}"]}}""", MediaType.APPLICATION_JSON))
        slowServer.expect(ExpectedCount.between(0, 1), requestTo("$users/role-mappings/realm/available"))
            .andRespond(withSuccess("[$defaultRoles]", MediaType.APPLICATION_JSON))
        val slow = KeycloakIdentityDirectory(IdentityProperties(baseUrl = "http://kc", clientSecret = "s3cret"), slowBuilder, slowClock)

        val error = assertThrows<IllegalStateException> { slow.revokeTenant(subject, tenant) }

        assertThat(error.message).contains("exceeded")
    }

    @Test
    fun `a rejected token is dropped and a new one is fetched next time`() {
        expectToken()
        server.expect(requestTo(users)).andExpect(method(HttpMethod.GET)).andRespond(withUnauthorizedRequest())
        expectToken()
        expectGet(users, """{"id":"$subject","attributes":{}}""")

        assertThrows<HttpClientErrorException.Unauthorized> { directory.assignTenant(subject, tenant) }
        directory.revokeTenant(subject, tenant) // not ours: stops after reading the user

        server.verify()
    }

    @Test
    fun `joining by invitation maps the analyst role, not responsible`() {
        val analyst = """{"id":"r-an","name":"analyst"}"""
        expectToken()
        expectGet(users, user)
        server.expect(requestTo(users)).andExpect(method(HttpMethod.PUT))
            .andExpect(content().json("""{"attributes":{"tenant_id":["${tenant.value}"]}}"""))
            .andRespond(withNoContent())
        expectGet("$users/role-mappings/realm", "[$defaultRoles]")
        expectGet("$users/role-mappings/realm/available", """[$responsible,$analyst]""")
        expectGet("$users/role-mappings/realm/composite", """[$defaultRoles,{"id":"r-reg","name":"registrant"}]""")
        server.expect(requestTo("$users/role-mappings/realm")).andExpect(method(HttpMethod.POST))
            .andExpect(content().json("[$analyst]", JsonCompareMode.STRICT))
            .andRespond(withNoContent())
        server.expect(requestTo("$users/role-mappings/realm")).andExpect(method(HttpMethod.DELETE))
            .andExpect(content().json("""[{"id":"r-default","name":"default-roles-alinha"}]"""))
            .andRespond(withNoContent())

        directory.joinTenant(subject, tenant, "analyst")

        server.verify()
    }

    @Test
    fun `members are the accounts with the tenant attribute, with their roles`() {
        val other = "8d0c1f4e-0000-4000-8000-000000000002"
        expectToken()
        server.expect(requestTo(containsString("/admin/realms/alinha/users?q=tenant_id:${tenant.value}")))
            .andExpect(method(HttpMethod.GET))
            .andRespond(
                withSuccess(
                    """[{"id":"$subject","email":"ana@empresa.pt","firstName":"Ana","lastName":"Silva",
                        "attributes":{"tenant_id":["${tenant.value}"]}},
                       {"id":"$other","email":"x@outra.pt","attributes":{"tenant_id":["${UUID.randomUUID()}"]}}]""",
                    MediaType.APPLICATION_JSON,
                ),
            )
        expectGet("$users/role-mappings/realm", """[{"id":"r-an","name":"analyst"}]""")

        val members = directory.members(tenant)

        // The second account came back from the search but is in another tenant: dropped, and its roles never read.
        assertThat(members).containsExactly(DirectoryMember(subject, "ana@empresa.pt", "Ana Silva", setOf("analyst")))
        server.verify()
    }

    // --- Accounts by email (organization#45) ----------------------------------------------------------------------

    private val byEmail = "http://kc/admin/realms/alinha/users?email=ana@empresa.pt&exact=true&briefRepresentation=false"

    @Test
    fun `an account found by email carries its organization, without reading its groups`() {
        expectToken()
        expectGet(byEmail, """[{"id":"$subject","email":"ana@empresa.pt","attributes":{"tenant_id":["${tenant.value}"]}}]""")

        assertThat(directory.accountByEmail("ana@empresa.pt")).isEqualTo(InviteeAccount(subject, tenant, consultant = false))
        server.verify()
    }

    @Test
    fun `an account with no organization is a consultant only when it is in the consultants group`() {
        expectToken()
        expectGet(byEmail, """[{"id":"$joao","email":"Ana@Empresa.pt"}]""")
        expectGroupsOf(joao, """[{"id":"g-cons","name":"consultants","path":"/consultants"}]""")

        assertThat(directory.accountByEmail("ana@empresa.pt")).isEqualTo(InviteeAccount(joao, null, consultant = true))
        server.verify()
    }

    @Test
    fun `a new account found by email has no organization and is not a consultant`() {
        expectToken()
        expectGet(byEmail, """[{"id":"$joao","email":"ana@empresa.pt"}]""")
        expectGroupsOf(joao, "[]")

        assertThat(directory.accountByEmail("ana@empresa.pt")).isEqualTo(InviteeAccount(joao, null, consultant = false))
        server.verify()
    }

    @Test
    fun `no account has the email when the search only finds others`() {
        expectToken()
        // Keycloak's email search is a filter we do not control: only the exact email counts.
        expectGet(byEmail, """[{"id":"$joao","email":"ana@empresa.pt.example"}]""")

        assertThat(directory.accountByEmail("ana@empresa.pt")).isNull()
        server.verify()
    }

    @Test
    fun `ending sessions signs the account out`() {
        expectToken()
        server.expect(requestTo("$users/logout")).andExpect(method(HttpMethod.POST))
            .andExpect(header("Authorization", "Bearer tok"))
            .andRespond(withNoContent())

        directory.endSessions(subject)

        server.verify()
    }

    // --- Consultants (FR04) -------------------------------------------------------------------------------------

    private val groups = "http://kc/admin/realms/alinha/groups?search=consultants&exact=true"
    private val members = "http://kc/admin/realms/alinha/groups/g-cons/members?first=0&max=100&briefRepresentation=false"
    private val marta = "8d0c1f4e-0000-4000-8000-0000000000aa"
    private val joao = "8d0c1f4e-0000-4000-8000-0000000000bb"
    private val other = TenantId(UUID.fromString("44444444-4444-4444-8444-444444444444"))

    private fun expectConsultantsGroup() {
        // `exact` search still returns groups whose subgroups match, so the path is checked again
        expectGet(groups, """[{"id":"g-cons","name":"consultants","path":"/consultants"}]""")
        expectGet(
            members,
            """[
              {"id":"$marta","username":"marta@alinha.pt","enabled":true,
               "attributes":{"tenants":["${tenant.value}","${other.value}","not-a-uuid"]}},
              {"id":"$joao","username":"joao@alinha.pt","enabled":true},
              {"id":"gone","username":"ex@alinha.pt","enabled":false,"attributes":{"tenants":["${tenant.value}"]}}
            ]""",
        )
    }

    @Test
    fun `lists the enabled members of the consultants group with their organizations`() {
        expectToken()
        expectConsultantsGroup()

        val consultants = directory.consultants()

        assertThat(consultants).containsExactly(
            Consultant(marta, setOf(tenant, other)),
            Consultant(joao, emptySet()),
        )
        server.verify()
    }

    @Test
    fun `lists each consultant's email, null when the account has none`() {
        expectToken()
        expectGet(groups, """[{"id":"g-cons","name":"consultants","path":"/consultants"}]""")
        expectGet(
            members,
            """[
              {"id":"$marta","username":"marta","email":"marta@alinha.pt","enabled":true,
               "attributes":{"tenants":["${tenant.value}"]}},
              {"id":"$joao","username":"joao","enabled":true}
            ]""",
        )

        val consultants = directory.consultants()

        assertThat(consultants).containsExactly(
            Consultant(marta, setOf(tenant), email = "marta@alinha.pt"),
            Consultant(joao, emptySet(), email = null),
        )
        server.verify()
    }

    @Test
    fun `lists each consultant's emergency phone without spaces, null when missing or not a phone number`() {
        expectToken()
        expectGet(groups, """[{"id":"g-cons","name":"consultants","path":"/consultants"}]""")
        expectGet(
            members,
            """[
              {"id":"$marta","username":"marta","enabled":true,
               "attributes":{"tenants":["${tenant.value}"],"emergency_phone":["+351 912\u00a0345 678"]}},
              {"id":"$joao","username":"joao","enabled":true,"attributes":{"emergency_phone":["ligue-me"]}},
              {"id":"ines","username":"ines","enabled":true},
              {"id":"rita","username":"rita","enabled":true,"attributes":{"emergency_phone":["912 345 67"]}},
              {"id":"rui","username":"rui","enabled":true,"attributes":{"emergency_phone":["  912345678 ","+351934567890"]}},
              {"id":"vera","username":"vera","enabled":true,"attributes":{"emergency_phone":["   "]}}
            ]""",
        )

        val consultants = directory.consultants()

        assertThat(consultants.map { it.subject to it.emergencyPhone }).containsExactly(
            marta to "+351912345678",
            joao to null,
            "ines" to null,
            "rita" to null,
            // Multi-valued by mistake: the first value counts, trimmed
            "rui" to "912345678",
            "vera" to null,
        )
        server.verify()
    }

    private fun expectGroupsOf(subject: String, groupsJson: String) =
        expectGet("http://kc/admin/realms/alinha/users/$subject/groups?search=consultants&briefRepresentation=true", groupsJson)

    @Test
    fun `assigning adds the organization to the consultant's tenants and keeps the other attributes`() {
        expectToken()
        val joaoUrl = "http://kc/admin/realms/alinha/users/$joao"
        expectGet(
            joaoUrl,
            """{"id":"$joao","username":"joao@alinha.pt","enabled":true,"attributes":{"locale":["pt"],"tenants":["${other.value}"]}}""",
        )
        expectGroupsOf(joao, """[{"id":"g-cons","name":"consultants","path":"/consultants"}]""")
        server.expect(requestTo(joaoUrl)).andExpect(method(HttpMethod.PUT))
            .andExpect(
                content().json(
                    """{"id":"$joao","username":"joao@alinha.pt","enabled":true,"attributes":{"locale":["pt"],"tenants":["${other.value}","${tenant.value}"]}}""",
                    JsonCompareMode.STRICT,
                ),
            )
            .andRespond(withNoContent())
        expectGet(joaoUrl, """{"id":"$joao","enabled":true,"attributes":{"tenants":["${other.value}","${tenant.value}"]}}""")

        directory.assign(joao, tenant)

        server.verify()
    }

    @Test
    fun `assigning writes again when another write replaced the consultant's tenants in between`() {
        expectToken()
        val joaoUrl = "http://kc/admin/realms/alinha/users/$joao"
        expectGet(joaoUrl, """{"id":"$joao","enabled":true,"attributes":{"tenants":["${other.value}"]}}""")
        expectGroupsOf(joao, """[{"id":"g-cons","name":"consultants","path":"/consultants"}]""")
        server.expect(requestTo(joaoUrl)).andExpect(method(HttpMethod.PUT)).andRespond(withNoContent())
        // An admin saved the account right after: our organization is gone, theirs is new.
        val third = UUID.randomUUID()
        expectGet(joaoUrl, """{"id":"$joao","enabled":true,"attributes":{"tenants":["${other.value}","$third"]}}""")
        server.expect(requestTo(joaoUrl)).andExpect(method(HttpMethod.PUT))
            .andExpect(
                content().json(
                    """{"id":"$joao","enabled":true,"attributes":{"tenants":["${other.value}","$third","${tenant.value}"]}}""",
                    JsonCompareMode.STRICT,
                ),
            )
            .andRespond(withNoContent())
        expectGet(joaoUrl, """{"id":"$joao","enabled":true,"attributes":{"tenants":["${other.value}","$third","${tenant.value}"]}}""")

        directory.assign(joao, tenant)

        server.verify()
    }

    @Test
    fun `assigning fails when the consultant's tenants keep being replaced, so nothing is recorded`() {
        expectToken()
        val joaoUrl = "http://kc/admin/realms/alinha/users/$joao"
        val without = """{"id":"$joao","enabled":true,"attributes":{"tenants":["${other.value}"]}}"""
        expectGet(joaoUrl, without)
        expectGroupsOf(joao, """[{"id":"g-cons","name":"consultants","path":"/consultants"}]""")
        repeat(ASSIGN_ATTEMPTS) {
            if (it > 0) expectGet(joaoUrl, without)
            server.expect(requestTo(joaoUrl)).andExpect(method(HttpMethod.PUT)).andRespond(withNoContent())
        }
        expectGet(joaoUrl, without)

        assertThrows<IllegalStateException> { directory.assign(joao, tenant) }
        server.verify()
    }

    @Test
    fun `assigning an organization the consultant already has writes nothing`() {
        expectToken()
        expectGet("http://kc/admin/realms/alinha/users/$marta", """{"id":"$marta","enabled":true,"attributes":{"tenants":["${tenant.value}"]}}""")
        expectGroupsOf(marta, """[{"id":"g-cons","name":"consultants","path":"/consultants"}]""")

        directory.assign(marta, tenant)

        server.verify() // no PUT expected
    }

    @Test
    fun `refuses to assign an account that left the consultants group`() {
        expectToken()
        expectGet("http://kc/admin/realms/alinha/users/$joao", """{"id":"$joao","enabled":true}""")
        // `search` also matches groups whose subgroups match, so the path is checked again
        expectGroupsOf(joao, """[{"id":"g-x","name":"consultants-old","path":"/consultants-old"}]""")

        assertThrows<ConsultantNotEligibleException> { directory.assign(joao, tenant) }
        server.verify()
    }

    @Test
    fun `refuses to assign an account only in a subgroup named like the consultants group`() {
        expectToken()
        expectGet("http://kc/admin/realms/alinha/users/$joao", """{"id":"$joao","enabled":true}""")
        expectGroupsOf(joao, """[{"id":"g-sub","name":"consultants","path":"/partners/consultants"}]""")

        assertThrows<ConsultantNotEligibleException> { directory.assign(joao, tenant) }
        server.verify()
    }

    @Test
    fun `refuses to assign a disabled account`() {
        expectToken()
        expectGet("http://kc/admin/realms/alinha/users/gone", """{"id":"gone","enabled":false}""")

        assertThrows<ConsultantNotEligibleException> { directory.assign("gone", tenant) }
        server.verify() // stops before reading its groups
    }

    @Test
    fun `refuses to assign an account deleted since the listing, as not a consultant`() {
        expectToken()
        server.expect(requestTo("http://kc/admin/realms/alinha/users/gone")).andExpect(method(HttpMethod.GET))
            .andRespond(withResourceNotFound())

        assertThrows<ConsultantNotEligibleException> { directory.assign("gone", tenant) }
        server.verify()
    }

    @Test
    fun `reads every page of the consultants group`() {
        expectToken()
        expectGet(groups, """[{"id":"g-cons","name":"consultants","path":"/consultants"}]""")
        val firstPage = (1..100).joinToString(",", "[", "]") { """{"id":"c-$it","enabled":true}""" }
        expectGet(members, firstPage)
        expectGet(
            "http://kc/admin/realms/alinha/groups/g-cons/members?first=100&max=100&briefRepresentation=false",
            """[{"id":"c-101","enabled":true,"attributes":{"tenants":["${tenant.value}"]}}]""",
        )

        val consultants = directory.consultants()

        assertThat(consultants).hasSize(101)
        assertThat(consultants.last()).isEqualTo(Consultant("c-101", setOf(tenant)))
        server.verify() // and no third page: the second was not full
    }

    @Test
    fun `a subgroup named like the consultants group is not the consultants group`() {
        expectToken()
        expectGet(groups, """[{"id":"g-partners","name":"partners","path":"/partners","subGroups":[{"id":"g-sub","name":"consultants","path":"/partners/consultants"}]},{"id":"g-cons","name":"consultants","path":"/consultants"}]""")
        expectGet(members, """[{"id":"$joao","enabled":true}]""")

        assertThat(directory.consultants()).containsExactly(Consultant(joao, emptySet()))
        server.verify() // members read from g-cons, not g-sub
    }

    private val search = """[{"id":"g-new","name":"consultants","path":"/consultants"}]"""
    private val newGroup = "http://kc/admin/realms/alinha/groups/g-new"
    private val newMembers = "$newGroup/members?first=0&max=100&briefRepresentation=false"
    private val available = """[{"id":"r-resp","name":"responsible"},{"id":"r-cons","name":"consultant"}]"""
    private val granted = """[{"id":"r-cons","name":"consultant"}]"""

    private fun expectGroupPost() =
        server.expect(requestTo("http://kc/admin/realms/alinha/groups")).andExpect(method(HttpMethod.POST))
            .andExpect(header("Authorization", "Bearer tok"))
            .andExpect(content().json("""{"name":"consultants"}""", JsonCompareMode.STRICT))

    private fun expectRoleGrant() {
        expectGet("$newGroup/role-mappings/realm", "[]")
        expectGet("$newGroup/role-mappings/realm/available", available)
        server.expect(requestTo("$newGroup/role-mappings/realm")).andExpect(method(HttpMethod.POST))
            .andExpect(content().json(granted, JsonCompareMode.STRICT))
            .andRespond(withNoContent())
    }

    @Test
    fun `listing consultants never creates the group`() {
        expectToken()
        expectGet(groups, """[{"id":"g-x","name":"consultants-old","path":"/consultants-old"}]""")

        assertThatThrownBy { directory.consultants() }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("Group 'consultants' is missing")
        server.verify() // and no POST
    }

    @Test
    fun `ensuring the consultants group changes nothing when it exists with the role`() {
        expectToken()
        expectGet(groups, search)
        expectGet("$newGroup/role-mappings/realm", granted)
        expectGet(newMembers, """[{"id":"$joao","enabled":true}]""")

        directory.ensureConsultantsGroup()

        server.verify()
    }

    @Test
    fun `ensuring the consultants group creates it, with the consultant role, when the realm lacks it`() {
        // An existing production realm is never re-imported, so the group from alinha-realm.json may be missing (#212).
        expectToken()
        expectGet(groups, "[]")
        expectGroupPost().andRespond(withStatus(HttpStatus.CREATED))
        expectGet(groups, search)
        expectRoleGrant()
        expectGet(newMembers, "[]")

        directory.ensureConsultantsGroup()

        server.verify()
    }

    @Test
    fun `a group left without the consultant role gets it`() {
        expectToken()
        expectGet(groups, search)
        expectRoleGrant()
        expectGet(newMembers, "[]")

        directory.ensureConsultantsGroup()

        server.verify()
    }

    @Test
    fun `a conflict on create uses the group that already exists`() {
        expectToken()
        expectGet(groups, "[]")
        expectGroupPost().andRespond(withStatus(HttpStatus.CONFLICT))
        expectGet(groups, search)
        expectGet("$newGroup/role-mappings/realm", granted)
        expectGet(newMembers, "[]")

        directory.ensureConsultantsGroup()

        server.verify()
    }

    @Test
    fun `a group that is missing and cannot be created is reported as missing`() {
        expectToken()
        expectGet(groups, "[]")
        expectGroupPost().andRespond(withStatus(HttpStatus.FORBIDDEN))

        assertThatThrownBy { directory.ensureConsultantsGroup() }
            .isInstanceOf(ConsultantsGroupMissingException::class.java)
            .hasCauseInstanceOf(HttpClientErrorException.Forbidden::class.java)
        server.verify()
    }

    @Test
    fun `a create that fails without an answer does not report the group as missing`() {
        expectToken()
        expectGet(groups, "[]")
        expectGroupPost().andRespond(withServerError())

        assertThatThrownBy { directory.ensureConsultantsGroup() }
            .isNotInstanceOf(ConsultantsGroupMissingException::class.java)
        server.verify()
    }

    @Test
    fun `a failed search does not report the group as missing`() {
        expectToken()
        server.expect(requestTo(groups)).andRespond(withServerError())

        assertThatThrownBy { directory.ensureConsultantsGroup() }
            .isNotInstanceOf(ConsultantsGroupMissingException::class.java)
        server.verify()
    }

    @Test
    fun `ensuring fails when the created group cannot be read back`() {
        expectToken()
        expectGet(groups, "[]")
        expectGroupPost().andRespond(withStatus(HttpStatus.CREATED))
        expectGet(groups, "[]")

        assertThatThrownBy { directory.ensureConsultantsGroup() }
            .isInstanceOf(ConsultantsGroupMissingException::class.java)
            .hasMessageContaining("could not be read back")
        server.verify()
    }

    @Test
    fun `ensuring fails when the group cannot get the consultant role`() {
        expectToken()
        expectGet(groups, search)
        expectGet("$newGroup/role-mappings/realm", "[]")
        expectGet("$newGroup/role-mappings/realm/available", """[{"id":"r-resp","name":"responsible"}]""")

        assertThatThrownBy { directory.ensureConsultantsGroup() }.hasMessageContaining("Realm role 'consultant' not found")
        server.verify()
    }

    @Test
    fun `a failed role mapping propagates, so the next check repairs the group`() {
        expectToken()
        expectGet(groups, search)
        expectGet("$newGroup/role-mappings/realm", "[]")
        expectGet("$newGroup/role-mappings/realm/available", available)
        server.expect(requestTo("$newGroup/role-mappings/realm")).andExpect(method(HttpMethod.POST))
            .andRespond(withServerError())

        assertThatThrownBy { directory.ensureConsultantsGroup() }.isInstanceOf(RestClientException::class.java)
        server.verify()
    }
}
