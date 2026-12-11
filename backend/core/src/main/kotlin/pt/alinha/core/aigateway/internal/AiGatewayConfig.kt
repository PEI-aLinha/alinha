package pt.alinha.core.aigateway.internal

import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AiServiceProperties::class, AssistantAgentProperties::class)
class AiGatewayConfig {
    @Bean
    fun knownSources(): KnownSources = KnownSources.fromClasspath()
}
