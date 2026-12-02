package pt.alinha.bff.config

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.oauth2.client.registration.ReactiveClientRegistrationRepository
import org.springframework.security.web.server.WebFilterExchange
import org.springframework.web.server.WebFilterChain
import pt.alinha.bff.BffProperties
import reactor.core.publisher.Mono
import java.net.URI

class LogoutSuccessHandlerTest {
    private val props = BffProperties(postLogoutUri = "https://app.example.test/")

    @Test
    fun `redirects to the post logout address when the client registration is not found`() {
        // Arrange
        val noRegistration = ReactiveClientRegistrationRepository { Mono.empty() }
        val handler = SecurityConfig(props).keycloakLogoutSuccessHandler(noRegistration)
        val exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/auth/logout"))

        // Act
        handler.onLogoutSuccess(
            WebFilterExchange(exchange, WebFilterChain { Mono.empty() }),
            TestingAuthenticationToken("someone", "n/a"),
        ).block()

        // Assert
        assertThat(exchange.response.statusCode).isEqualTo(HttpStatus.FOUND)
        assertThat(exchange.response.headers.location).isEqualTo(URI.create(props.postLogoutUri))
    }
}
