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
import org.springframework.transaction.support.TransactionOperations
import tools.jackson.dataformat.yaml.YAMLMapper

/**
 * The evidence maps (alinha#29): the repository's own map, the loader's checks against the catalogue, and the same
 * schema/loader parity as [CatalogueSchemaParityTest] (CI checks the files against the schema, the application against
 * the loader).
 */
class EvidenceMapLoaderTest {

    @TempDir
    lateinit var frameworksDir: Path

    private val schema: Schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
        .getSchema(Files.readString(RepoFrameworks.evidenceMapSchema))

    private fun schemaErrors(yaml: String): Int = schema.validate(YAMLMapper().readTree(yaml)).size

    /** The repository's catalogues and maps, loaded as the application does. */
    private fun repoMaps(): List<EvidenceMap> =
        EvidenceMapLoader(RepoFrameworks.dir).loadAll(CatalogueLoader(RepoFrameworks.dir).loadAll())

    @Test
    fun `the nis2-qnrcs v1 map gives the code-repository checks their technical controls`() {
        val map = repoMaps().single { it.framework == "nis2-qnrcs" && it.catalogueVersion == 1 }

        assertThat(map.mappingVersion).isEqualTo(3)
        assertThat(map.controlsFor("external-surface", "caa")).containsExactly("PR.SP-1-B")
        assertThat(map.controlsFor("external-surface", "dnssec")).containsExactly("PR.SP-1-B")
        assertThat(map.controlsFor("code-repository", "branch_protection")).containsExactlyInAnyOrder("PR.SP-4-S", "ID.GA-9-E")
        assertThat(map.controlsFor("code-repository", "required_reviews")).containsExactlyInAnyOrder("PR.SP-4-S", "PR.SP-4-E")
        assertThat(map.controlsFor("code-repository", "dependency_alerts"))
            .containsExactlyInAnyOrder("ID.AR-1-B", "ID.AR-7-B", "ID.AR-7-E")
        assertThat(map.controlsFor("code-repository", "secret_scanning")).containsExactlyInAnyOrder("PR.SP-4-S", "PR.SP-4-E")
    }

    @Test
    fun `the essential-practices v1 map gives dependency alerts to updated software`() {
        val map = repoMaps().single { it.framework == "essential-practices" && it.catalogueVersion == 1 }

        assertThat(map.mappingVersion).isEqualTo(2)
        assertThat(map.controlsFor("code-repository", "dependency_alerts")).containsExactly("EP.DEV-1")
    }

    @Test
    fun `a check or provider the map does not know is evidence for nothing`() {
        val map = repoMaps().single { it.framework == "nis2-qnrcs" }

        assertThat(map.controlsFor("code-repository", "signed_commits")).isEmpty()
        assertThat(map.controlsFor("external-surface", "branch_protection")).isEmpty()
    }

    @Test
    fun `every map in the repository passes the schema`() {
        val files = Files.walk(RepoFrameworks.dir).use { paths ->
            paths.filter { it.fileName.toString().matches(Regex("evidence-v\\d+\\.yaml")) }.toList()
        }
        assertThat(files).isNotEmpty()
        files.forEach { assertThat(schemaErrors(Files.readString(it))).describedAs(it.toString()).isZero() }
    }

    @Test
    fun `the valid map is accepted by both the schema and the loader`() {
        assertThat(schemaErrors(VALID)).isZero()
        assertThat(load(VALID).single().controlsFor("code-repository", "mfa_enforced")).containsExactly("CTRL-MFA")
    }

    @Test
    fun `a folder with no map has none, and a catalogue without one is fine`() {
        writeCatalogue()

        assertThat(loader().loadAll(catalogues())).isEmpty()
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidMaps")
    fun `a map the schema refuses is refused by the loader too`(name: String, yaml: String) {
        assertThat(schemaErrors(yaml)).describedAs("the schema refuses $name").isPositive()
        assertThatThrownBy { load(yaml) }.describedAs("the loader refuses $name").isInstanceOf(InvalidCatalogueException::class.java)
    }

    @Test
    fun `a control the catalogue version does not have stops the load, naming it`() {
        assertThatThrownBy { load(VALID.replace("[CTRL-MFA]", "[CTRL-NOPE]")) }
            .hasMessageContaining("unknown control 'CTRL-NOPE'")
    }

    @Test
    fun `a control that is not technical cannot take provider evidence`() {
        assertThatThrownBy { load(VALID.replace("[CTRL-MFA]", "[CTRL-POLICY]")) }
            .hasMessageContaining("'CTRL-POLICY', which is not technical")
    }

    @Test
    fun `a map for a catalogue version that does not exist stops the load`() {
        writeCatalogue()
        frameworksDir.resolve("nis2-qnrcs/evidence-v2.yaml").writeText(VALID.replace("catalogueVersion: 1", "catalogueVersion: 2"))

        assertThatThrownBy { loader().loadAll(catalogues()) }.hasMessageContaining("catalogue nis2-qnrcs/v2 does not exist")
    }

    @Test
    fun `the framework and version must match the folder and the file name`() {
        assertThatThrownBy { load(VALID.replace("framework: nis2-qnrcs", "framework: soc-cmm")) }
            .hasMessageContaining("does not match folder 'nis2-qnrcs'")
        assertThatThrownBy { load(VALID.replace("catalogueVersion: 1", "catalogueVersion: 3")) }
            .hasMessageContaining("does not match the file name 'evidence-v1.yaml'")
    }

    @Test
    fun `a misnamed map file stops the load instead of being skipped`() {
        writeCatalogue()
        frameworksDir.resolve("nis2-qnrcs/evidence-v1.yml").writeText(VALID)

        assertThatThrownBy { loader().loadAll(catalogues()) }.hasMessageContaining("not evidence-v<n>.yaml")
    }

    @Test
    fun `a check or a provider listed twice is refused, which the schema cannot see`() {
        val twiceCheck = VALID + "\n      - check: mfa_enforced\n        controls: [CTRL-MFA]"
        val twiceProvider = VALID + "\n  - provider: code-repository\n    checks:\n      - check: other_check\n        controls: [CTRL-MFA]"

        assertThatThrownBy { load(twiceCheck) }.hasMessageContaining("duplicate check 'mfa_enforced'")
        assertThatThrownBy { load(twiceProvider) }.hasMessageContaining("duplicate provider 'code-repository'")
    }

    @Test
    fun `a broken map stops the registry at start-up`() {
        writeCatalogue()
        frameworksDir.resolve("nis2-qnrcs/evidence-v1.yaml").writeText(VALID.replace("[CTRL-MFA]", "[CTRL-NOPE]"))
        val registry = CatalogueRegistry(
            frameworksDir.toString(),
            {},
            TransactionOperations.withoutTransaction(),
        )

        assertThatThrownBy { registry.onStartup() }.isInstanceOf(InvalidCatalogueException::class.java)
    }

    @Test
    fun `the registry serves each version's map, and none for a version without one`() {
        writeCatalogue()
        frameworksDir.resolve("nis2-qnrcs/evidence-v1.yaml").writeText(VALID)
        val registry = CatalogueRegistry(
            frameworksDir.toString(),
            {},
            TransactionOperations.withoutTransaction(),
        ).also { it.onStartup() }

        assertThat(registry.evidenceMap("nis2-qnrcs", 1)!!.controlsFor("code-repository", "mfa_enforced")).containsExactly("CTRL-MFA")
        assertThat(registry.evidenceMap("nis2-qnrcs", 2)).isNull()
        assertThat(registry.evidenceMap("soc-cmm", 1)).isNull()
    }

    @Test
    fun `a provider check is evidence for the controls of every offered map, and the versions add up`() {
        writeCatalogue()
        frameworksDir.resolve("nis2-qnrcs/evidence-v1.yaml").writeText(VALID.replace("mappingVersion: 1", "mappingVersion: 3"))
        val registry = CatalogueRegistry(
            frameworksDir.toString(),
            {},
            TransactionOperations.withoutTransaction(),
        ).also { it.onStartup() }

        assertThat(registry.evidenceControlsFor("code-repository", "mfa_enforced")).containsExactly("CTRL-MFA")
        assertThat(registry.evidenceControlsFor("code-repository", "unmapped")).isEmpty()
        assertThat(registry.evidenceControlsFor("other-provider", "mfa_enforced")).isEmpty()
        assertThat(registry.evidenceMappingVersion()).isEqualTo(3)
    }

    private fun loader() = EvidenceMapLoader(frameworksDir)

    private fun catalogues() = CatalogueLoader(frameworksDir).loadAll()

    /** Writes the fixture catalogue and [yaml] as its v1 map, then loads the maps. */
    private fun load(yaml: String): List<EvidenceMap> {
        writeCatalogue()
        frameworksDir.resolve("nis2-qnrcs/evidence-v1.yaml").writeText(yaml)
        return loader().loadAll(catalogues())
    }

    /** nis2-qnrcs v1 with one technical control (CTRL-MFA) and one that is not (CTRL-POLICY). */
    private fun writeCatalogue() {
        val dir = frameworksDir.resolve("nis2-qnrcs/v1").createDirectories()
        dir.resolve(CatalogueLoader.CATALOGUE_FILE).writeText(
            """
            framework: nis2-qnrcs
            version: 1
            title: "NIS2"
            sources:
              - "Decreto-Lei n.º 125/2025"
            levels:
              - id: basic
                label: "Básico"
            requirements:
              - id: RJC-27-1-i
                reference: "DL 125/2025, art. 27.º, n.º 1, al. i)"
                text: "Autenticação multifator"
                controls: [CTRL-MFA, CTRL-POLICY]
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
                    answers: ["yes", "no"]
              - id: CTRL-POLICY
                title: "Política aprovada"
                level: basic
                technical: false
                evidence:
                  - "Documento"
                questions:
                  - id: CTRL-POLICY-Q1
                    text: "Há uma política?"
                    explanation: "Explicação."
                    example: "Exemplo."
                    answers: ["yes", "no"]
            """.trimIndent(),
        )
    }

    companion object {
        private val VALID = """
            framework: nis2-qnrcs
            catalogueVersion: 1
            mappingVersion: 1
            providers:
              - provider: code-repository
                checks:
                  - check: mfa_enforced
                    controls: [CTRL-MFA]
        """.trimIndent()

        @JvmStatic
        fun invalidMaps(): List<Array<Any>> = listOf(
            "an unknown property" to VALID.replace("mappingVersion: 1", "mappingVersion: 1\nowner: someone"),
            "no providers" to VALID.substringBefore("providers:") + "providers: []",
            "a provider with no checks" to VALID.substringBefore("    checks:") + "    checks: []",
            "a check with no controls" to VALID.replace("[CTRL-MFA]", "[]"),
            "the same control twice in a check" to VALID.replace("[CTRL-MFA]", "[CTRL-MFA, CTRL-MFA]"),
            "a check id in upper case" to VALID.replace("check: mfa_enforced", "check: MFA_ENFORCED"),
            "a provider id with spaces" to VALID.replace("provider: code-repository", "provider: code repository"),
            "a control id in lower case" to VALID.replace("[CTRL-MFA]", "[ctrl-mfa]"),
            "mapping version 0" to VALID.replace("mappingVersion: 1", "mappingVersion: 0"),
            "no mapping version" to VALID.replace("mappingVersion: 1\n", ""),
            "a quoted mapping version" to VALID.replace("mappingVersion: 1", "mappingVersion: \"1\""),
            "a null control" to VALID.replace("[CTRL-MFA]", "[CTRL-MFA, ~]"),
            "a null check" to VALID.replace("    checks:\n", "    checks:\n      - ~\n"),
        ).map { arrayOf<Any>(it.first, it.second) }
    }
}
