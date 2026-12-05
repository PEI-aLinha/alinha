package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import pt.alinha.core.aigateway.AiGateway
import tools.jackson.databind.json.JsonMapper
import java.util.function.Supplier

/** Until the gateway redacts and audits (#33), it exists only where someone asks for it. */
class HttpAiGatewayWiringTest {
    private val context = ApplicationContextRunner()
        .withBean(JsonMapper::class.java, Supplier { JsonMapper.builder().build() })
        .withUserConfiguration(AiContractValidator::class.java, HttpAiGateway::class.java)

    @Test
    fun `no AI Gateway by default, even with a service token`() {
        context.withPropertyValues("alinha.ai-service.token=t").run {
            assertThat(it).hasNotFailed().doesNotHaveBean(AiGateway::class.java)
        }
    }

    @Test
    fun `the AI Gateway is wired when it is switched on`() {
        context.withPropertyValues("alinha.ai-service.enabled=true").run {
            assertThat(it).hasNotFailed().hasSingleBean(AiGateway::class.java)
        }
    }
}
