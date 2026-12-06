package pt.alinha.bff.auth

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.security.oauth2.client.registration.ClientRegistration
import org.springframework.security.oauth2.client.registration.InMemoryReactiveClientRegistrationRepository
import org.springframework.security.oauth2.core.AuthorizationGrantType
import org.springframework.web.util.UriComponentsBuilder
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

class SignUpAuthorizationRequestResolverTest {
    private val registration = ClientRegistration.withRegistrationId("keycloak")
        .clientId("bff")
        .clientSecret("secret")
        .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
        .redirectUri("{baseUrl}/login/oauth2/code/{registrationId}")
        .scope("openid")
        .authorizationUri("https://id.example.test/auth")
        .tokenUri("https://id.example.test/token")
        .build()
    private val resolver = SignUpAuthorizationRequestResolver(InMemoryReactiveClientRegistrationRepository(registration))

    private fun resolve(path: String) =
        resolver.resolve(MockServerWebExchange.from(MockServerHttpRequest.get(path))).block()!!

    private fun queryOf(uri: String) = UriComponentsBuilder.fromUriString(uri).build().queryParams

    @Test
    fun `asks the identity provider for its registration page when the login is a sign-up`() {
        // Act
        val request = resolve("/oauth2/authorization/keycloak?signup")

        // Assert
        val query = queryOf(request.authorizationRequestUri)
        // Exactly once: Keycloak refuses a repeated parameter ("duplicated parameter").
        assertThat(query["prompt"]).containsExactly("create")
        assertThat(query.getFirst("client_id")).isEqualTo("bff")
        assertThat(URLDecoder.decode(query.getFirst("state"), StandardCharsets.UTF_8)).isEqualTo(request.state)
        assertThat(query.getFirst("code_challenge")).isNotBlank()
    }

    @Test
    fun `leaves a normal login unchanged`() {
        // Act
        val request = resolve("/oauth2/authorization/keycloak")

        // Assert
        assertThat(queryOf(request.authorizationRequestUri).containsKey("prompt")).isFalse()
    }
}
