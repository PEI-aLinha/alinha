package pt.alinha

import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.transaction.support.TransactionOperations
import pt.alinha.core.compliance.CatalogueRegistry

/** What the shipped `application.yml` (and the demo profile) offer to a new assessment (#233). */
class ReleasedCataloguesConfigTest {

    @TempDir
    lateinit var frameworksDir: Path

    @Test
    fun `the production configuration does not offer an unreleased framework`() {
        withFrameworks { registry ->
            assertThat(registry.latest("nis2-qnrcs")).isNotNull()
            assertThat(registry.latest("soc-cmm")).isNull()
        }
    }

    @Test
    fun `the demo profile offers drafts`() {
        withFrameworks("spring.profiles.active=demo") { registry ->
            assertThat(registry.latest("soc-cmm")).isNotNull()
        }
    }

    private fun withFrameworks(vararg properties: String, check: (CatalogueRegistry) -> Unit) {
        write("nis2-qnrcs")
        write("soc-cmm")
        frameworksDir.resolve("RELEASES").writeText("nis2-qnrcs/v1\n")
        ApplicationContextRunner()
            .withInitializer(ConfigDataApplicationContextInitializer())
            .withPropertyValues("FRAMEWORKS_DIR=$frameworksDir", *properties)
            .withBean(TransactionOperations::class.java, { TransactionOperations.withoutTransaction() })
            .withUserConfiguration(CatalogueRegistry::class.java)
            .run { check(it.getBean(CatalogueRegistry::class.java)) }
    }

    private fun write(framework: String) {
        val dir = frameworksDir.resolve(framework).resolve("v1").createDirectories()
        dir.resolve("catalogue.yaml").writeText(
            """
            framework: $framework
            version: 1
            title: "$framework"
            sources:
              - "Fonte"
            requirements:
              - id: REQ-1
                reference: "Ref"
                text: "Texto"
                controls: [CTRL-MFA]
            controls:
              - id: CTRL-MFA
                title: "Autenticação com dois fatores"
                level: basic
                technical: true
                evidence:
                  - "Evidência"
                questions:
                  - id: CTRL-MFA-Q1
                    text: "Pergunta"
                    explanation: "Explicação"
                    example: "Exemplo"
                    answers: ["yes", "no"]
            """.trimIndent(),
        )
    }
}
