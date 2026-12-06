package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider
import org.springframework.core.type.filter.AssignableTypeFilter
import pt.alinha.core.aigateway.AiGateway

/** #208: two PRs each brought a gateway; with two beans the application context would not start. */
class SingleAiGatewayTest {
    @Test
    fun `exactly one AiGateway implementation is a component of the core`() {
        val scanner = ClassPathScanningCandidateComponentProvider(false)
        scanner.addIncludeFilter(AssignableTypeFilter(AiGateway::class.java))
        // Test doubles live next to this class: a fake gateway in a test must not fail this check.
        val testClasses = locationOf(SingleAiGatewayTest::class.java)

        val found = scanner.findCandidateComponents("pt.alinha").mapNotNull { it.beanClassName }
            .filter { locationOf(Class.forName(it)) != testClasses }

        assertThat(found).containsExactly(DefaultAiGateway::class.java.name)
    }

    private fun locationOf(type: Class<*>) = type.protectionDomain.codeSource?.location
}
