package pt.alinha

import java.nio.file.Path
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.core.env.StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME
import org.springframework.transaction.support.TransactionOperations
import pt.alinha.core.compliance.CatalogueRegistry
import pt.alinha.core.compliance.FrameworkNotReleasedException

/** What the shipped `application.yml` (and the demo profile) offer to a new assessment (#233). */
class ReleasedCataloguesConfigTest {

    @TempDir
    lateinit var frameworksDir: Path

    @Test
    fun `the production configuration does not offer an unreleased framework`() {
        withFrameworks { registry ->
            assertThat(registry.latest("nis2-qnrcs")).isNotNull()
            assertThatThrownBy { registry.latest("soc-cmm") }.isInstanceOf(FrameworkNotReleasedException::class.java)
        }
    }

    @Test
    fun `the demo profile offers drafts`() {
        withFrameworks("spring.profiles.active=demo") { registry ->
            assertThat(registry.latest("soc-cmm")).isNotNull()
        }
    }

    private fun withFrameworks(vararg properties: String, check: (CatalogueRegistry) -> Unit) {
        writeFrameworksWithADraft(frameworksDir)
        ApplicationContextRunner()
            // What this machine exports (FRAMEWORKS_RELEASED_ONLY, ...) must not stand in for the shipped defaults.
            .withInitializer { it.environment.propertySources.remove(SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME) }
            .withInitializer(ConfigDataApplicationContextInitializer())
            .withPropertyValues("FRAMEWORKS_DIR=$frameworksDir", *properties)
            .withBean(TransactionOperations::class.java, { TransactionOperations.withoutTransaction() })
            .withUserConfiguration(CatalogueRegistry::class.java)
            .run { check(it.getBean(CatalogueRegistry::class.java)) }
    }
}
