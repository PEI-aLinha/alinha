plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.spring)
    alias(libs.plugins.spring.boot)
}

dependencies {
    implementation(platform(libs.spring.boot.bom))
    implementation(platform(libs.spring.cloud.bom))

    implementation(libs.spring.boot.starter.webflux)
    implementation(libs.spring.boot.starter.webclient)
    implementation(libs.spring.cloud.starter.gateway.server.webflux)
    implementation(libs.spring.boot.starter.security.oauth2.client)
    implementation(libs.spring.boot.starter.data.redis.reactive)
    implementation(libs.spring.boot.starter.session.data.redis)
    implementation(libs.spring.boot.starter.actuator)
    implementation(libs.spring.cloud.starter.vault.config) // the Keycloak client secret from OpenBao (NFR09)
    implementation(libs.kotlin.reflect)
    implementation(libs.jackson.module.kotlin)

    testImplementation(libs.spring.boot.starter.test)
    testImplementation(libs.spring.boot.starter.webflux.test)
    testImplementation(libs.spring.boot.starter.security.test)
    testImplementation(libs.reactor.test)
    testImplementation(libs.testcontainers.junit.jupiter) // Redis for the back-channel logout tests
}

// The Spring context tests run with the local dev values (http cookie), without OpenBao, and with a test client secret
// (in production it comes from secret/alinha/bff).
tasks.test {
    systemProperty("spring.profiles.active", "dev")
    systemProperty("spring.cloud.vault.enabled", "false")
    systemProperty("spring.security.oauth2.client.registration.keycloak.client-secret", "test-bff-secret")
}
