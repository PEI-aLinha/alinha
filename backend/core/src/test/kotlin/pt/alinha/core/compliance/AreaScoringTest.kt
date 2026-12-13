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
import org.springframework.transaction.support.TransactionOperations
import tools.jackson.dataformat.yaml.YAMLMapper

/** The per-area score: the pure calculation, the map's checks against its catalogue and the repository's own maps. */
class AreaScoringTest {

    @TempDir
    lateinit var frameworksDir: Path

    private val schema: Schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
        .getSchema(Files.readString(RepoFrameworks.areaMapSchema))

    private fun schemaErrors(yaml: String): Int = schema.validate(YAMLMapper().readTree(yaml)).size

    private fun evaluation(vararg status: Pair<String, ControlStatus>) = Evaluation(
        engineVersion = "v-test", currentLevel = null, targetLevel = "basic", coverage = 0.0,
        controls = status.map { (id, s) -> ControlEvaluation(id, "basic", s, id.substringBefore('.'), null) },
        framework = "nis2-qnrcs", catalogueVersion = 1, domains = emptyList(), gaps = emptyList(),
    )

    private fun map(vararg areas: Pair<String, List<String>>) =
        AreaMap("nis2-qnrcs", 1, 4, areas.map { AreaControls(it.first, it.second) })

    @Test
    fun `an area is the share of its evaluated controls that are compliant`() {
        val scores = AreaScoring.of(
            map("people" to listOf("A.1", "A.2"), "technology" to listOf("B.1", "B.2", "B.3", "B.4")),
            evaluation(
                "A.1" to ControlStatus.COMPLIANT, "A.2" to ControlStatus.GAP,
                "B.1" to ControlStatus.COMPLIANT, "B.2" to ControlStatus.COMPLIANT, "B.3" to ControlStatus.COMPLIANT,
                "B.4" to ControlStatus.PARTIAL,
            ),
        )

        assertThat(scores.mappingVersion).isEqualTo(4)
        assertThat(scores.engineVersion).isEqualTo("v-test")
        assertThat(scores.areas.map { it.area }).containsExactly(ScoreArea.PEOPLE, ScoreArea.TECHNOLOGY, ScoreArea.PROCESSES)
        assertThat(scores.areas[0]).isEqualTo(AreaScore(ScoreArea.PEOPLE, 0.5, 2, 1))
        assertThat(scores.areas[1]).isEqualTo(AreaScore(ScoreArea.TECHNOLOGY, 0.75, 4, 3))
    }

    @Test
    fun `an area with no evaluated control has no coverage, never 0`() {
        val scores = AreaScoring.of(
            map("people" to listOf("A.1"), "processes" to listOf("C.9")),
            evaluation("A.1" to ControlStatus.GAP),
        )

        assertThat(scores.areas[0].coverage).isEqualTo(0.0)
        assertThat(scores.areas[1]).isEqualTo(AreaScore(ScoreArea.TECHNOLOGY, null, 0, 0))
        assertThat(scores.areas[2]).isEqualTo(AreaScore(ScoreArea.PROCESSES, null, 0, 0))
    }

    @Test
    fun `controls the map does not list count only as unmapped`() {
        val scores = AreaScoring.of(
            map("people" to listOf("A.1")),
            evaluation("A.1" to ControlStatus.COMPLIANT, "Z.1" to ControlStatus.GAP, "Z.2" to ControlStatus.COMPLIANT),
        )

        assertThat(scores.unmappedControls).isEqualTo(2)
        assertThat(scores.areas.sumOf { it.evaluatedControls }).isEqualTo(1)
    }

    @Test
    fun `the same map and evaluation always give the same scores`() {
        val m = map("people" to listOf("A.1"))
        val e = evaluation("A.1" to ControlStatus.COMPLIANT)

        assertThat(AreaScoring.of(m, e)).isEqualTo(AreaScoring.of(m, e))
    }

    @Test
    fun `a version without an area map is not scored`() {
        writeCatalogue()
        val registry = registry()

        assertThat(AreaScoring(registry).score(evaluation("CTRL-A" to ControlStatus.COMPLIANT))).isNull()
    }

    @Test
    fun `the registry scores an evaluation with the map of its catalogue version`() {
        writeCatalogue()
        frameworksDir.resolve("nis2-qnrcs/areas-v1.yaml").writeText(VALID)

        val scores = AreaScoring(registry()).score(evaluation("CTRL-A" to ControlStatus.COMPLIANT, "CTRL-B" to ControlStatus.GAP))!!

        assertThat(scores.areas[0]).isEqualTo(AreaScore(ScoreArea.PEOPLE, 1.0, 1, 1))
        assertThat(scores.areas[1]).isEqualTo(AreaScore(ScoreArea.TECHNOLOGY, 0.0, 1, 0))
        assertThat(scores.unmappedControls).isZero()
    }

    @Test
    fun `a control the catalogue version does not have stops the load, naming it`() {
        assertThatThrownBy { load(VALID.replace("[CTRL-A]", "[CTRL-NOPE]")) }
            .isInstanceOf(InvalidCatalogueException::class.java)
            .hasMessageContaining("unknown control 'CTRL-NOPE'")
    }

    @Test
    fun `a control in two areas, an unknown area and a duplicate are refused`() {
        assertThatThrownBy { load(VALID.replace("[CTRL-B]", "[CTRL-A]")) }.hasMessageContaining("'CTRL-A' is in more than one area")
        assertThatThrownBy { load(VALID.replace("area: technology", "area: money")) }.hasMessageContaining("area 'money' is not one of")
        assertThatThrownBy { load(VALID.replace("[CTRL-A]", "[CTRL-A, CTRL-A]")) }.hasMessageContaining("duplicate control 'CTRL-A'")
        assertThatThrownBy { load(VALID.replace("area: technology", "area: people")) }.hasMessageContaining("duplicate area 'people'")
    }

    @Test
    fun `the schema refuses what the loader refuses`() {
        assertThat(schemaErrors(VALID)).isZero()
        assertThat(schemaErrors(VALID.replace("area: technology", "area: money"))).isPositive()
        assertThat(schemaErrors(VALID.replace("mappingVersion: 1", "mappingVersion: 1\nowner: x"))).isPositive()
        assertThat(schemaErrors(VALID.replace("[CTRL-A]", "[]"))).isPositive()
    }

    @Test
    fun `the framework, the version and the file name must agree`() {
        assertThatThrownBy { load(VALID.replace("framework: nis2-qnrcs", "framework: soc-cmm")) }
            .hasMessageContaining("does not match folder 'nis2-qnrcs'")
        assertThatThrownBy { load(VALID.replace("catalogueVersion: 1", "catalogueVersion: 3")) }
            .hasMessageContaining("does not match the file name 'areas-v1.yaml'")
    }

    @Test
    fun `a misnamed map file stops the load instead of being skipped`() {
        writeCatalogue()
        frameworksDir.resolve("nis2-qnrcs/areas-v1.yml").writeText(VALID)

        assertThatThrownBy { AreaMapLoader(frameworksDir).loadAll(CatalogueLoader(frameworksDir).loadAll()) }
            .hasMessageContaining("not areas-v<n>.yaml")
    }

    @Test
    fun `every area map of the repository passes the schema and its catalogue, and lists real controls only`() {
        val files = Files.walk(RepoFrameworks.dir).use { paths ->
            paths.filter { it.fileName.toString().matches(Regex("areas-v\\d+\\.yaml")) }.toList()
        }
        assertThat(files).isNotEmpty()
        files.forEach { assertThat(schemaErrors(Files.readString(it))).describedAs(it.toString()).isZero() }

        val catalogues = CatalogueLoader(RepoFrameworks.dir).loadAll()
        val maps = AreaMapLoader(RepoFrameworks.dir).loadAll(catalogues)

        assertThat(maps.map { it.framework }).contains("nis2-qnrcs", "essential-practices")
        maps.forEach { map ->
            val catalogue = catalogues.single { it.framework == map.framework && it.version == map.catalogueVersion }
            val mapped = map.areas.flatMap { it.controls }
            // The repository maps cover every control: a new control must be placed in an area on purpose.
            assertThat(mapped).describedAs(map.framework).containsExactlyInAnyOrderElementsOf(catalogue.controls.map { it.id })
        }
    }

    private fun registry() = CatalogueRegistry(frameworksDir.toString(), {}, TransactionOperations.withoutTransaction())
        .also { it.onStartup() }

    private fun load(yaml: String): List<AreaMap> {
        writeCatalogue()
        frameworksDir.resolve("nis2-qnrcs/areas-v1.yaml").writeText(yaml)
        return AreaMapLoader(frameworksDir).loadAll(CatalogueLoader(frameworksDir).loadAll())
    }

    private fun writeCatalogue() {
        fun control(id: String) = """
              - id: $id
                title: "$id"
                level: basic
                technical: false
                evidence:
                  - "Documento"
                questions:
                  - id: $id-Q1
                    text: "Há?"
                    explanation: "Explicação."
                    example: "Exemplo."
                    answers: ["yes", "no"]
        """.trimIndent().prependIndent("  ")
        val dir = frameworksDir.resolve("nis2-qnrcs/v1").createDirectories()
        dir.resolve(CatalogueLoader.CATALOGUE_FILE).writeText(
            "framework: nis2-qnrcs\nversion: 1\ntitle: \"NIS2\"\nsources:\n  - \"DL 125/2025\"\nlevels:\n  - id: basic\n    label: \"Básico\"\n" +
                "requirements:\n  - id: R-1\n    reference: \"art. 1\"\n    text: \"Texto\"\n    controls: [CTRL-A, CTRL-B]\n" +
                "controls:\n${control("CTRL-A")}\n${control("CTRL-B")}\n",
        )
    }

    companion object {
        private val VALID = """
            framework: nis2-qnrcs
            catalogueVersion: 1
            mappingVersion: 1
            areas:
              - area: people
                controls: [CTRL-A]
              - area: technology
                controls: [CTRL-B]
        """.trimIndent()
    }
}
