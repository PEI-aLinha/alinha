// Assembles the core and ALL plugins into a single deployable (Spring Boot + Modulith).
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.spring)
    alias(libs.plugins.spring.boot)
}

// Every subproject living under plugins/** (the submodules).
val pluginProjects = rootProject.subprojects.filter {
    it.projectDir.toPath().startsWith(rootDir.toPath().resolve("plugins"))
}

dependencies {
    implementation(platform(libs.spring.boot.bom))
    implementation(platform(libs.spring.modulith.bom))
    implementation(platform(libs.spring.cloud.bom))

    implementation(project(":core"))
    pluginProjects.forEach { implementation(it) }

    implementation(libs.spring.boot.starter.webmvc)
    implementation(libs.spring.boot.starter.actuator)
    implementation(libs.spring.boot.starter.flyway)
    implementation(libs.spring.modulith.starter.core)
    implementation(libs.spring.modulith.starter.jdbc) // events persisted in PostgreSQL
    implementation(libs.spring.cloud.starter.vault.config) // secrets from OpenBao (NFR09)
    implementation(libs.kotlin.reflect)
    implementation(libs.jackson.module.kotlin)
    runtimeOnly(libs.flyway.postgresql)
    runtimeOnly(libs.postgresql)

    testImplementation(libs.spring.boot.starter.test)
    testImplementation(libs.spring.modulith.starter.test)
    testImplementation(libs.spring.boot.starter.webmvc.test) // UnreleasedFrameworkStartTest
    testImplementation(libs.spring.boot.starter.security.oauth2.resource.server) // its fake JwtDecoder
    testImplementation(libs.archunit.junit5) // TenantFilterBypassTest
    testImplementation(libs.spring.boot.starter.data.jpa) // TenantFilterBypassTest fixtures
    testImplementation(libs.testcontainers.junit.jupiter) // ApplicationContextTest
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.jackson.dataformat.yaml) // PluginYamlConsistencyTest
    testImplementation(libs.checker.qual) // Hibernate Session signatures carry its annotations (Kotlin 2.4 reads them)
}

// Tests (ModularityTest, CI) run without OpenBao: no secrets are needed to verify the modules.
tasks.test {
    // ModularityTest (ArchUnit) plus the full-context integration tests need more than the default heap in CI: every
    // distinct Spring context stays cached in the one test JVM, and the plugins' assistant tools grew them (the 512 MB
    // default ran out: "Could not complete execution for Gradle Test Executor").
    maxHeapSize = "1536m"
    // DemoSeedIntegrationTest reads these outside the module: a change to them alone must run the tests again.
    inputs.file(rootProject.file("deploy/keycloak/alinha-realm.json"))
        .withPropertyName("demoRealm").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(rootProject.file("scripts/reset-demo.sh"))
        .withPropertyName("demoResetScript").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("spring.cloud.vault.enabled", "false")
    // With Vault off, db.* is not resolved. Take it from the environment (no credentials in code);
    // context tests should use Testcontainers (@ServiceConnection / @DynamicPropertySource), which overrides these.
    systemProperty("db.username", System.getenv("DB_USER") ?: "")
    systemProperty("db.password", System.getenv("DB_PASSWORD") ?: "")
    // RbacDocTest compares docs/rbac.md with the code: a doc edit alone must rerun it.
    inputs.file(rootProject.file("docs/rbac.md")).withPathSensitivity(PathSensitivity.RELATIVE)
}
