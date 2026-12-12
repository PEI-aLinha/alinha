package pt.alinha

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.boot.context.properties.source.ConfigurationPropertySources
import org.springframework.core.env.MutablePropertySources
import org.springframework.core.io.ClassPathResource
import java.time.Duration

/** The retention defaults in application.yml are the ones the services' `@Value` fallbacks use, and `180d` is a Duration. */
class AssistantRetentionConfigTest {
    private val binder: Binder = run {
        val sources = MutablePropertySources()
        YamlPropertySourceLoader().load("application", ClassPathResource("application.yml")).forEach { sources.addLast(it) }
        Binder(ConfigurationPropertySources.from(sources))
    }

    @Test
    fun `the portfolio retention is 180 days and converts to a Duration`() {
        assertThat(binder.bind("alinha.assistant.portfolio-retention", Duration::class.java).get()).isEqualTo(Duration.ofDays(180))
        assertThat(binder.bind("alinha.assistant.retention", Duration::class.java).get()).isEqualTo(Duration.ofDays(180))
    }

    @Test
    fun `the retention crons are the ones the services default to`() {
        assertThat(binder.bind("alinha.assistant.portfolio-retention-cron", String::class.java).get()).isEqualTo("0 45 3 * * *")
        assertThat(binder.bind("alinha.assistant.retention-cron", String::class.java).get()).isEqualTo("0 30 3 * * *")
    }
}
