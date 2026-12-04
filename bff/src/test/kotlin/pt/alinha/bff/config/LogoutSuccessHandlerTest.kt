package pt.alinha.bff.config

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.http.HttpStatus
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.oauth2.client.registration.ClientRegistration
import org.springframework.security.oauth2.client.registration.ReactiveClientRegistrationRepository
import org.springframework.security.oauth2.core.AuthorizationGrantType
import org.springframework.security.web.server.WebFilterExchange
import org.springframework.web.server.WebFilterChain
import org.springframework.web.util.UriComponentsBuilder
import pt.alinha.bff.BffProperties
import reactor.core.publisher.Mono
import java.net.URI

@ExtendWith(OutputCaptureExtension::class)
class LogoutSuccessHandlerTest {
    private val props = BffProperties(
        postLogoutUri = "https://app.example.test/",
        endSessionUri = "https://id.example.test/logout",
    )

    @Test
    fun `ends the identity provider session, naming the client and where to come back`() {
        // Arrange
        val registration = ClientRegistration.withRegistrationId(props.registrationId)
            .clientId("alinha-bff")
            .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
            .redirectUri("{baseUrl}/login/oauth2/code/{registrationId}")
            .authorizationUri("https://id.example.test/auth")
            .tokenUri("https://id.example.test/token")
            .build()

        // Act
        val exchange = logout { Mono.just(registration) }

        // Assert
        assertThat(exchange.response.statusCode).isEqualTo(HttpStatus.FOUND)
        val location = UriComponentsBuilder.fromUri(exchange.response.headers.location!!).build()
        assertThat(location.path).isEqualTo("/logout")
        assertThat(location.queryParams.toSingleValueMap().keys)
            .containsExactlyInAnyOrder("client_id", "post_logout_redirect_uri")
        assertThat(location.queryParams.getFirst("client_id")).isEqualTo("alinha-bff")
    }

    @Test
    fun `redirects to the post logout address and warns when the client registration is not found`(output: CapturedOutput) {
        val exchange = logout { Mono.empty() }

        assertThat(exchange.response.statusCode).isEqualTo(HttpStatus.FOUND)
        assertThat(exchange.response.headers.location).isEqualTo(URI.create(props.postLogoutUri))
        assertThat(output.all).contains("WARN", "Client registration '${props.registrationId}' not found")
    }

    private fun logout(registrations: ReactiveClientRegistrationRepository): MockServerWebExchange {
        val exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/auth/logout"))
        SecurityConfig(props).keycloakLogoutSuccessHandler(registrations).onLogoutSuccess(
            WebFilterExchange(exchange, WebFilterChain { Mono.empty() }),
            TestingAuthenticationToken("someone", "n/a"),
        ).block()
        return exchange
    }
}
