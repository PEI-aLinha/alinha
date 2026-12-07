package pt.alinha.core.compliance

import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.ApplicationEventPublisher
import org.springframework.transaction.support.TransactionOperations

@ExtendWith(OutputCaptureExtension::class)
class CatalogueRegistryTest {

    @TempDir
    lateinit var frameworksDir: Path

    private val published = mutableListOf<Any>()
    private val events = ApplicationEventPublisher { published += it }

    @Test
    fun `does not publish events until onReady is called`() {
        write("nis2-qnrcs", 1)
        val registry = registry()

        registry.onStartup()
        assertThat(published).isEmpty()

        registry.onReady()
        assertThat(published).hasSize(1)
    }

    @Test
    fun `warns, naming the folder, when it holds no catalogue at all`(output: CapturedOutput) {
        registry().onStartup()

        assertThat(output.all).contains("No catalogue found in").contains(frameworksDir.toAbsolutePath().normalize().toString())
    }

    @Test
    fun `does not warn about an empty folder when there are catalogues`(output: CapturedOutput) {
        write("nis2-qnrcs", 1)

        registry().onStartup()

        assertThat(output.all).doesNotContain("No catalogue found")
    }

    @Test
    fun `announces every version on startup`() {
        write("nis2-qnrcs", 1)
        write("nis2-qnrcs", 2)

        registry().also { it.onStartup(); it.onReady() }

        assertThat(published.map { it as CatalogueVersionPublished }.map { Triple(it.framework, it.version, it.title) })
            .containsExactly(Triple("nis2-qnrcs", 1, "NIS2 v1"), Triple("nis2-qnrcs", 2, "NIS2 v2"))
    }

    @Test
    fun `keeps old versions so existing assessments stay pinned`() {
        write("nis2-qnrcs", 1)
        write("nis2-qnrcs", 2)
        val registry = registry().also { it.onStartup(); it.onReady() }

        assertThat(registry.get("nis2-qnrcs", 1)?.version).isEqualTo(1)
        assertThat(registry.latest("nis2-qnrcs")?.version).isEqualTo(2)
        assertThat(registry.get("nis2-qnrcs", 3)).isNull()
    }

    @Test
    fun `an invalid catalogue stops the startup`() {
        write("nis2-qnrcs", 1, title = "")

        assertThatThrownBy { registry().onStartup() }
            .isInstanceOf(InvalidCatalogueException::class.java)
            .hasMessageContaining("title must not be blank")
    }

    @Test
    fun `a loaded version does not change when its file changes on disk`() {
        write("nis2-qnrcs", 1)
        val registry = registry().also { it.onStartup(); it.onReady() }

        write("nis2-qnrcs", 1, title = "Titulo Alterado")

        assertThat(registry.get("nis2-qnrcs", 1)?.title).isEqualTo("NIS2 v1")
    }

    @Test
    fun `finds every framework that uses a canonical control`() {
        write("nis2-qnrcs", 1)
        write("gdpr", 1)
        val registry = registry().also { it.onStartup(); it.onReady() }

        assertThat(registry.frameworksWithControl("CTRL-MFA")).containsExactly("gdpr", "nis2-qnrcs")
        assertThat(registry.frameworksWithControl("CTRL-UNKNOWN")).isEmpty()
    }

    @Test
    fun `released-only offers new work only the versions in RELEASES`() {
        write("nis2-qnrcs", 1)
        write("nis2-qnrcs", 2)
        write("soc-cmm", 1)
        release("nis2-qnrcs/v1")

        val registry = registry(releasedOnly = true).also { it.onStartup(); it.onReady() }

        assertThat(registry.latest("nis2-qnrcs")?.version).isEqualTo(1)
        assertUnreleased(registry, "soc-cmm")
        assertThat(registry.latest("iso-27001")).isNull()
        assertThat(registry.all().map { it.framework to it.version }).containsExactly("nis2-qnrcs" to 1)
        assertThat(registry.frameworksWithControl("CTRL-MFA")).containsExactly("nis2-qnrcs")
        assertThat(published).hasSize(1)
    }

    @Test
    fun `an assessment pinned to a version no longer listed still resolves it`() {
        write("nis2-qnrcs", 1)
        write("nis2-qnrcs", 2)
        release("nis2-qnrcs/v1")

        val registry = registry(releasedOnly = true).also { it.onStartup() }

        assertThat(registry.get("nis2-qnrcs", 2)?.version).isEqualTo(2)
    }

    @Test
    fun `unset, released-only is on when the folder has a RELEASES file`() {
        write("nis2-qnrcs", 1)
        write("soc-cmm", 1)
        release("nis2-qnrcs/v1")

        val registry = registry().also { it.onStartup() }

        assertUnreleased(registry, "soc-cmm")
    }

    @Test
    fun `released-only off offers drafts`() {
        write("nis2-qnrcs", 1)
        write("soc-cmm", 1)
        release("nis2-qnrcs/v1")

        val registry = registry(releasedOnly = false).also { it.onStartup() }

        assertThat(registry.latest("soc-cmm")?.version).isEqualTo(1)
    }

    @Test
    fun `released-only without a RELEASES file stops the startup`() {
        write("nis2-qnrcs", 1)

        assertThatThrownBy { registry(releasedOnly = true).onStartup() }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("RELEASES")
    }

    private fun assertUnreleased(registry: CatalogueRegistry, framework: String) {
        assertThatThrownBy { registry.latest(framework) }
            .isInstanceOfSatisfying(FrameworkNotReleasedException::class.java) {
                assertThat(it.statusCode.value()).isEqualTo(404)
                assertThat(it.body.properties).containsEntry("code", "FRAMEWORK_NOT_RELEASED")
            }
    }

    private fun registry(releasedOnly: Boolean? = null) =
        CatalogueRegistry(frameworksDir.toString(), events, TransactionOperations.withoutTransaction(), releasedOnly)

    private fun release(vararg versions: String) {
        frameworksDir.resolve(CatalogueLoader.RELEASES_FILE).writeText(versions.joinToString("\n"))
    }

    private fun write(framework: String, version: Int, title: String = "NIS2 v$version") {
        val dir = frameworksDir.resolve(framework).resolve("v$version").createDirectories()
        dir.resolve(CatalogueLoader.CATALOGUE_FILE).writeText(
            """
            framework: $framework
            version: $version
            title: "$title"
            sources:
              - "Fonte"
            levels:
              - id: basic
                label: "Básico"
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
