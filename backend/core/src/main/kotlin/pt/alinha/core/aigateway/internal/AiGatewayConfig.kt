package pt.alinha.core.aigateway.internal

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
class AiGatewayConfig {
    @Bean
    fun knownSources(): KnownSources = KnownSources.fromClasspath()
}
