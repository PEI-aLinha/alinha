package pt.alinha.bff.config

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.http.HttpStatus
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.security.oauth2.core.OAuth2AuthenticationException
import org.springframework.security.oauth2.core.OAuth2Error
import org.springframework.security.web.server.WebFilterExchange
import org.springframework.web.server.WebFilterChain
import pt.alinha.bff.BffProperties
import reactor.core.publisher.Mono
import java.net.URI

@ExtendWith(OutputCaptureExtension::class)
class LoginFailureHandlerTest {
    private val props = BffProperties(afterLoginUri = "https://app.example.test/")

    @Test
    fun `sends a failed login back to the app, not to the BFF's own login page`(output: CapturedOutput) {
        // Arrange: a second tab comes back from Keycloak with a state the first tab already used.
        val exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/login/oauth2/code/keycloak?code=x&state=y"))
        val error = OAuth2AuthenticationException(OAuth2Error("authorization_request_not_found"))

        // Act
        SecurityConfig(props).loginFailureHandler()
            .onAuthenticationFailure(WebFilterExchange(exchange, WebFilterChain { Mono.empty() }), error)
            .block()

        // Assert
        assertThat(exchange.response.statusCode).isEqualTo(HttpStatus.FOUND)
        assertThat(exchange.response.headers.location).isEqualTo(URI.create(props.afterLoginUri))
        assertThat(output.all).contains("WARN", "authorization_request_not_found")
    }
}
