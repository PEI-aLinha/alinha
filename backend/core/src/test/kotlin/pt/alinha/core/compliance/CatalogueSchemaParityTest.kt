package pt.alinha.core.compliance

import com.networknt.schema.Schema
import com.networknt.schema.SchemaRegistry
import com.networknt.schema.SpecificationVersion
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.dataformat.yaml.YAMLMapper

/**
 * The loader re-implements the rules of `contracts/frameworks/catalogue.v1.schema.json` by hand (CI checks the files
 * against the schema, the application against the loader). Nothing else ties the two, so this runs the same
 * catalogues through both: a catalogue one refuses and the other accepts is a drift to fix (alinha#85).
 */
class CatalogueSchemaParityTest {

    @TempDir
    lateinit var frameworksDir: Path

    private fun schemaOf(file: Path): Schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
        .getSchema(Files.readString(file))

    private val schema: Schema = schemaOf(RepoFrameworks.catalogueSchema)
    private val schemaV2: Schema = schemaOf(RepoFrameworks.catalogueSchemaV2)

    private fun schemaErrors(yaml: String): Int = schema.validate(YAMLMapper().readTree(yaml)).size

    /** As `scripts/validate-frameworks.sh`: a catalogue that declares `levels:` is in the v2 format, the others in v1. */
    private fun schemaErrorsOfFile(yaml: String): Int =
        (if (yaml.lineSequence().any { it.startsWith("levels:") }) schemaV2 else schema).validate(YAMLMapper().readTree(yaml)).size

    private fun loaderRejects(yaml: String): Boolean {
        val dir = frameworksDir.resolve("nis2-qnrcs/v1").createDirectories()
        dir.resolve(CatalogueLoader.CATALOGUE_FILE).writeText(yaml)
        frameworksDir.resolve(CatalogueLoader.RELEASES_FILE).writeText("nis2-qnrcs/v1\n")
        return runCatching { CatalogueLoader(frameworksDir).loadAll() }.isFailure
    }

    @Test
    fun `the valid catalogue is accepted by both`() {
        assertThat(schemaErrors(VALID)).isZero()
        assertThat(loaderRejects(VALID)).isFalse()
    }

    @Test
    fun `every real catalogue passes the schema, so the loader and CI agree on the files in the repo`() {
        val files = Files.walk(RepoFrameworks.dir).use { paths ->
            paths.filter { it.fileName.toString() == CatalogueLoader.CATALOGUE_FILE }.toList()
        }
        assertThat(files).isNotEmpty()
        files.forEach { assertThat(schemaErrorsOfFile(Files.readString(it))).describedAs(it.toString()).isZero() }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidCatalogues")
    fun `a catalogue the schema refuses is refused by the loader too`(name: String, yaml: String) {
        assertThat(schemaErrors(yaml)).describedAs("the schema refuses $name").isPositive()
        assertThat(loaderRejects(yaml)).describedAs("the loader refuses $name").isTrue()
    }

    @Test
    fun `a malformed file names itself`() {
        val dir = frameworksDir.resolve("nis2-qnrcs/v1").createDirectories()
        dir.resolve(CatalogueLoader.CATALOGUE_FILE).writeText("framework: [unclosed")
        frameworksDir.resolve(CatalogueLoader.RELEASES_FILE).writeText("nis2-qnrcs/v1\n")

        assertThatThrownBy { CatalogueLoader(frameworksDir).loadAll() }.hasMessageContaining(CatalogueLoader.CATALOGUE_FILE)
    }

    companion object {
        private val VALID = """
            framework: nis2-qnrcs
            version: 1
            title: "NIS2"
            sources:
              - "Decreto-Lei n.º 125/2025"
            requirements:
              - id: RJC-27-1-i
                reference: "DL 125/2025, art. 27.º, n.º 1, al. i)"
                text: "Autenticação multifator"
                controls: [CTRL-MFA]
            controls:
              - id: CTRL-MFA
                title: "Autenticação com dois fatores"
                level: basic
                technical: true
                evidence:
                  - "Configuração"
                questions:
                  - id: CTRL-MFA-Q1
                    text: "Pedem um segundo fator?"
                    explanation: "Explicação."
                    example: "Exemplo."
                    answers: ["yes", "partial", "no", "unknown"]
        """.trimIndent()

        @JvmStatic
        fun invalidCatalogues(): List<Array<Any>> = listOf(
            "a control with no expected evidence" to VALID.replace("evidence:\n      - \"Configuração\"", "evidence: []"),
            "no sources" to VALID.replace("sources:\n  - \"Decreto-Lei n.º 125/2025\"", "sources: []"),
            "an empty title" to VALID.replace("title: \"NIS2\"", "title: \"\""),
            "an unknown property" to VALID.replace("title: \"NIS2\"", "title: \"NIS2\"\nowner: someone"),
            "a requirement with no controls" to VALID.replace("controls: [CTRL-MFA]", "controls: []"),
            "a control id in lower case" to VALID.replace("CTRL-MFA", "ctrl-mfa"),
            "a control without the technical flag" to VALID.replace(Regex("""\n *technical: true"""), ""),
            "a level the scale does not have" to VALID.replace("level: basic", "level: enormous"),
            "a question without an example" to VALID.replace(Regex("""\n *example: "Exemplo\.""""), ""),
            "no questions" to VALID.substringBefore("questions:") + "questions: []",
        ).map { arrayOf<Any>(it.first, it.second) }
    }
}
