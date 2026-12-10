plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.spring)
    alias(libs.plugins.kotlin.jpa)
}

dependencies {
    implementation(platform(libs.spring.boot.bom))
    implementation(platform(libs.spring.modulith.bom))
    implementation(platform(libs.spring.cloud.bom))
    testImplementation(platform(libs.spring.boot.bom))

    api(project(":plugin-api"))

    implementation(libs.spring.boot.starter.webmvc)
    implementation(libs.spring.boot.starter.data.jpa)
    implementation(libs.spring.modulith.starter.core)
    implementation(libs.kotlin.reflect)
    implementation(libs.jackson.module.kotlin)
    implementation(libs.jackson.dataformat.yaml)
    implementation(libs.spring.vault.core) // TenantSecretStore on OpenBao (KV v2)
    implementation(libs.spring.boot.starter.data.redis) // job outbox relay -> Redis Streams (RNF02)
    implementation(libs.json.schema.validator) // job envelopes and AI Service bodies checked against contracts/
    implementation(libs.micrometer.core) // alerts on provisioning failures
    implementation(libs.spring.boot.health) // the consultants group health indicator

    implementation(libs.spring.boot.starter.security.oauth2.resource.server) // Keycloak JWTs + RBAC

    testImplementation(libs.spring.boot.starter.test)
    testImplementation(libs.spring.modulith.events.api) // @ApplicationModuleListener in the wiring test
    testImplementation(libs.spring.boot.starter.webmvc.test)
    testImplementation(libs.spring.boot.starter.security.oauth2.resource.server.test)
    testImplementation(libs.spring.boot.starter.actuator)
    testImplementation(libs.testcontainers.vault)
    testImplementation(libs.testcontainers.junit.jupiter)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.spring.boot.starter.flyway) // audit tests run the real core migrations
    testRuntimeOnly(libs.flyway.postgresql)
    testRuntimeOnly(libs.postgresql)

}

// contracts/ is the single source of the job and AI Service formats (Kotlin and Python): ship them in the jar,
// without the examples (those are for the tests).
tasks.processResources {
    from(rootProject.file("contracts/jobs")) {
        include("*.schema.json")
        into("contracts/jobs")
    }
    from(rootProject.file("contracts/ai")) {
        include("*.yaml")
        into("contracts/ai")
    }
    // The operations the assistant may propose (ADR 0019): data, read at runtime.
    from(rootProject.file("contracts/assistant")) {
        include("*.yaml")
        into("contracts/assistant")
    }
    // The legislation references of the AI Service's knowledge index (written by ai-service/scripts/ingest.py): the
    // AI Gateway refuses a draft whose sources are not in this list.
    from(rootProject.file("ai-service/knowledge/index/references.json")) {
        into("ai")
        rename { "known-sources.json" }
    }
}

// OpenBaoTenantSecretStoreTest runs with the real app policy from deploy/openbao.
// The contract tests read the shared examples in contracts/<area>/examples (the Python tests use the same files).
tasks.test {
    systemProperty("alinha.openbao.policy-dir", rootProject.file("deploy/openbao").absolutePath)
    systemProperty("alinha.contracts-dir", rootProject.file("contracts").absolutePath)
    inputs.dir(rootProject.file("contracts")).withPropertyName("contracts").withPathSensitivity(PathSensitivity.RELATIVE)
}
