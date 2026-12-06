package pt.alinha

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.ConfigurationPropertySources
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.core.io.ClassPathResource
import java.time.Duration

/** application.yml binds over the defaults of `alinha.ai-service`, so the value that counts is the one written there (#35). */
class AiTimeoutConfigurationTest {

    @Test
    fun `the application waits 125 seconds for the AI Service, a margin above its 120 second LLM timeout`() {
        val sources = YamlPropertySourceLoader().load("application", ClassPathResource("application.yml"))
        val binder = Binder(ConfigurationPropertySources.from(sources))

        assertThat(binder.bind("alinha.ai-service.read-timeout", Duration::class.java).get()).isEqualTo(Duration.ofSeconds(125))
    }
}
