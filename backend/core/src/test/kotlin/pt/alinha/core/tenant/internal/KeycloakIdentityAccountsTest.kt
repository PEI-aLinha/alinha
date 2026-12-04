package pt.alinha.core.tenant.internal

import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.startsWith
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers.header
import org.springframework.test.web.client.match.MockRestRequestMatchers.method
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withResourceNotFound
import org.springframework.test.web.client.response.MockRestResponseCreators.withServerError
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess
import org.springframework.web.client.RestClientException
import org.springframework.web.client.RestClient
import pt.alinha.pluginapi.TenantId
import java.util.UUID

/** [IdentityAccounts.account]: one account's name and organizations, for showing who did what (#204). */
class KeycloakIdentityAccountsTest {
    private val builder = RestClient.builder()
    private val server = MockRestServiceServer.bindTo(builder).build()
    private val directory = KeycloakIdentityDirectory(
        IdentityProperties(baseUrl = "http://kc", clientSecret = "s3cret"),
        builder,
    )

    private val subject = "8d0c1f4e-0000-4000-8000-000000000001"
    private val tenant = TenantId(UUID.fromString("33333333-3333-4333-8333-333333333333"))
    private val other = TenantId(UUID.fromString("44444444-4444-4444-8444-444444444444"))
    private val user = "http://kc/admin/realms/alinha/users/$subject"

    private fun expectToken() {
        server.expect(requestTo("http://kc/realms/alinha/protocol/openid-connect/token"))
            .andExpect(method(HttpMethod.POST))
            .andRespond(withSuccess("""{"access_token":"tok","expires_in":300}""", MediaType.APPLICATION_JSON))
    }

    @Test
    fun `reads the account's name and organizations`() {
        expectToken()
        server.expect(requestTo(user)).andExpect(method(HttpMethod.GET)).andExpect(header("Authorization", "Bearer tok"))
            .andRespond(
                withSuccess(
                    """{"id":"$subject","firstName":"Ana","lastName":"Silva","email":"ana@empresa.pt",
                       "attributes":{"tenant_id":["${tenant.value}"],"tenants":["${other.value}","not-a-uuid"]}}""",
                    MediaType.APPLICATION_JSON,
                ),
            )

        val account = directory.account(subject)

        assertThat(account).isEqualTo(DirectoryAccount(subject, "Ana Silva", tenant, setOf(other)))
        server.verify()
    }

    @Test
    fun `an account without a name or organizations has none`() {
        expectToken()
        server.expect(requestTo(user)).andRespond(withSuccess("""{"id":"$subject"}""", MediaType.APPLICATION_JSON))

        assertThat(directory.account(subject)).isEqualTo(DirectoryAccount(subject, null, null, emptySet()))
    }

    @Test
    fun `a deleted account is null`() {
        expectToken()
        server.expect(requestTo(user)).andRespond(withResourceNotFound())

        assertThat(directory.account(subject)).isNull()
    }

    @Test
    fun `an identity provider failure propagates`() {
        expectToken()
        server.expect(requestTo(user)).andRespond(withServerError())

        assertThrows<RestClientException> { directory.account(subject) }
    }

    private val usersOfTenant = "http://kc/admin/realms/alinha/users?q=tenant_id:${tenant.value}"
    private val groups = "http://kc/admin/realms/alinha/groups?search=consultants&exact=true"
    private val groupMembers = "http://kc/admin/realms/alinha/groups/g-cons/members?first=0&max=100&briefRepresentation=false"

    private fun expectUsersOfTenant() {
        server.expect(requestTo(startsWith(usersOfTenant))).andRespond(
            withSuccess(
                """[{"id":"ana","firstName":"Ana","attributes":{"tenant_id":["${tenant.value}"]}},
                    {"id":"eva","firstName":"Eva","attributes":{"tenant_id":["${other.value}"]}}]""",
                MediaType.APPLICATION_JSON,
            ),
        )
    }

    @Test
    fun `lists the organization's users and its assigned consultants, nobody else`() {
        expectToken()
        expectUsersOfTenant()
        server.expect(requestTo(groups))
            .andRespond(withSuccess("""[{"id":"g-cons","name":"consultants","path":"/consultants"}]""", MediaType.APPLICATION_JSON))
        server.expect(requestTo(groupMembers)).andRespond(
            withSuccess(
                """[{"id":"marta","firstName":"Marta","enabled":true,"attributes":{"tenants":["${tenant.value}"]}},
                    {"id":"joao","firstName":"João","enabled":true,"attributes":{"tenants":["${other.value}"]}}]""",
                MediaType.APPLICATION_JSON,
            ),
        )

        assertThat(directory.accountsIn(tenant)).containsExactly(
            DirectoryAccount("ana", "Ana", tenant, emptySet()),
            DirectoryAccount("marta", "Marta", null, setOf(tenant)),
        )
        server.verify()
    }

    @Test
    fun `a realm without the consultants group still lists the organization's users`() {
        expectToken()
        expectUsersOfTenant()
        server.expect(requestTo(groups)).andRespond(withSuccess("[]", MediaType.APPLICATION_JSON))

        assertThat(directory.accountsIn(tenant).map { it.subject }).containsExactly("ana")
        server.verify()
    }
}
