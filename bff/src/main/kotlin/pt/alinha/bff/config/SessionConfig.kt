package pt.alinha.bff.config

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.web.server.session.CookieWebSessionIdResolver
import org.springframework.web.server.session.WebSessionIdResolver
import pt.alinha.bff.BffProperties
import java.time.Duration

/** The session cookie's absolute lifetime. Anything kept per session in Redis (the OIDC session registry) expires with it. */
val SESSION_MAX_AGE: Duration = Duration.ofHours(8)

@Configuration
class SessionConfig(private val props: BffProperties) {

    /** Session cookie contract: HttpOnly + SameSite=Lax, Secure outside local http development. */
    @Bean
    fun webSessionIdResolver(): WebSessionIdResolver = CookieWebSessionIdResolver().apply {
        setCookieName("ALINHA_SESSION")
        setCookieMaxAge(SESSION_MAX_AGE)
        addCookieInitializer {
            it.path("/").httpOnly(true).secure(props.cookieSecure).sameSite("Lax")
        }
    }
}
