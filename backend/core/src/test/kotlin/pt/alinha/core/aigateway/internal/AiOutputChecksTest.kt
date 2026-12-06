package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pt.alinha.core.aigateway.AiDraftItem
import pt.alinha.core.aigateway.AiDraftRejectedException
import pt.alinha.core.aigateway.AiDraftRejection
import pt.alinha.core.aigateway.AiTask
import pt.alinha.core.aigateway.AiTask.EXPLANATION
import pt.alinha.core.aigateway.AiTask.ROADMAP
import tools.jackson.databind.json.JsonMapper
import java.time.Instant

class AiOutputChecksTest {
    private val checks = AiOutputChecks(
        AiContractValidator(JsonMapper.builder().build()),
        KnownSources(setOf(REG, RJC)),
    )

    private val actions = listOf("ID.GA-1-B", "PR.SD-5-B")

    private fun item(id: String, rank: Int?, rationale: String = "Fazer [$REG].", sources: List<String> = listOf(REG)) =
        mapOf("actionId" to id, "rationale" to rationale, "sources" to sources) +
            if (rank != null) mapOf("rank" to rank) else emptyMap()

    private val rankedItems = listOf(item("PR.SD-5-B", 2), item("ID.GA-1-B", 1))

    private fun body(
        text: String = "Definir a política [$REG].",
        sources: List<String> = listOf(REG),
        items: List<Map<String, Any?>> = rankedItems,
    ): Map<String, Any?> = mapOf(
        "text" to text,
        "model" to "fake/eu-model-1",
        "promptVersion" to "roadmap.v3",
        "sources" to sources,
        "generatedAt" to "2026-12-01T10:00:00+00:00",
        "aiGenerated" to true,
        "requiresHumanReview" to true,
        "items" to items,
    )

    private fun check(body: Map<String, Any?>, task: AiTask = ROADMAP) = checks.check(body, task, actions)

    private fun rejection(body: Map<String, Any?>, task: AiTask = ROADMAP) =
        assertThrows<AiDraftRejectedException> { check(body, task) }.reason

    @Test
    fun `a valid draft citing known sources becomes an AiDraft with its items in rank order`() {
        val draft = check(body() + ("tokensUsed" to 512)) // unknown response fields are ignored

        assertThat(draft.text).isEqualTo("Definir a política [$REG].")
        assertThat(draft.model).isEqualTo("fake/eu-model-1")
        assertThat(draft.promptVersion).isEqualTo("roadmap.v3")
        assertThat(draft.sources).containsExactly(REG)
        assertThat(draft.generatedAt).isEqualTo(Instant.parse("2026-12-01T10:00:00Z"))
        assertThat(draft.aiGenerated).isTrue()
        assertThat(draft.requiresHumanReview).isTrue()
        assertThat(draft.items).containsExactly(
            AiDraftItem("ID.GA-1-B", 1, "Fazer [$REG].", listOf(REG)),
            AiDraftItem("PR.SD-5-B", 2, "Fazer [$REG].", listOf(REG)),
        )
    }

    @Test
    fun `an explanation has items without rank, in the order of the answer`() {
        val draft = check(body(items = listOf(item("PR.SD-5-B", null), item("ID.GA-1-B", null))), EXPLANATION)

        assertThat(draft.items.map { it.actionId }).containsExactly("PR.SD-5-B", "ID.GA-1-B")
        assertThat(draft.items.map { it.rank }).containsOnlyNulls()
    }

    @Test
    fun `aiGenerated missing or false is NOT_LABELLED`() {
        assertThat(rejection(body() - "aiGenerated")).isEqualTo(AiDraftRejection.NOT_LABELLED)
        assertThat(rejection(body() + ("aiGenerated" to false))).isEqualTo(AiDraftRejection.NOT_LABELLED)
    }

    @Test
    fun `a body that breaks the contract is INVALID_FORMAT`() {
        assertThat(rejection(body() - "generatedAt")).isEqualTo(AiDraftRejection.INVALID_FORMAT)
        assertThat(rejection(body() + ("requiresHumanReview" to false))).isEqualTo(AiDraftRejection.INVALID_FORMAT)
        assertThat(rejection(body(items = listOf(item("ID.GA-1-B", 0), item("PR.SD-5-B", 1)))))
            .isEqualTo(AiDraftRejection.INVALID_FORMAT)
    }

    @Test
    fun `no sources is NO_SOURCES`() {
        assertThat(rejection(body(sources = emptyList()))).isEqualTo(AiDraftRejection.NO_SOURCES)
    }

    @Test
    fun `a source not in the known list is UNKNOWN_SOURCE`() {
        val madeUp = "Lei 99/2099, art. 1.º"
        assertThat(rejection(body(text = "Fazer X [$madeUp].", sources = listOf(madeUp))))
            .isEqualTo(AiDraftRejection.UNKNOWN_SOURCE)
    }

    @Test
    fun `a source the text does not cite in brackets is SOURCE_NOT_CITED`() {
        assertThat(rejection(body(text = "Definir a política, segundo o $REG."))).isEqualTo(AiDraftRejection.SOURCE_NOT_CITED)
    }

    @Test
    fun `a longer citation does not count for a shorter source`() {
        assertThat(rejection(body(text = "Ver [$RJC, n.º 1].", sources = listOf(RJC))))
            .isEqualTo(AiDraftRejection.SOURCE_NOT_CITED)
    }

    @Test
    fun `a source cited inside a group like A semicolon B counts`() {
        val draft = check(body(text = "Fazer X [$RJC; $REG].", sources = listOf(RJC, REG)))
        assertThat(draft.sources).containsExactly(RJC, REG)
    }

    @Test
    fun `case and spacing differences in source and citation are accepted`() {
        val draft = check(body(text = "Fazer X [regulamento 756/2026,  art. 1.º].", sources = listOf("REGULAMENTO 756/2026, art. 1.º")))
        assertThat(draft.sources).containsExactly("REGULAMENTO 756/2026, art. 1.º")
    }

    @Test
    fun `an item source that is unknown or not cited in its own rationale is refused`() {
        val madeUp = "Lei 99/2099, art. 1.º"
        val unknown = listOf(item("ID.GA-1-B", 1, "Fazer [$madeUp].", listOf(madeUp)), item("PR.SD-5-B", 2))
        val notCited = listOf(item("ID.GA-1-B", 1, "Fazer, segundo o $RJC.", listOf(RJC)), item("PR.SD-5-B", 2))

        assertThat(rejection(body(items = unknown))).isEqualTo(AiDraftRejection.UNKNOWN_SOURCE)
        assertThat(rejection(body(items = notCited))).isEqualTo(AiDraftRejection.SOURCE_NOT_CITED)
    }

    @Test
    fun `items that are not the actions sent, each exactly once, are ITEMS_MISMATCH`() {
        val invented = listOf(item("ID.GA-1-B", 1), item("XX.XX-9-B", 2))
        val repeated = listOf(item("ID.GA-1-B", 1), item("ID.GA-1-B", 2))
        val missing = listOf(item("ID.GA-1-B", 1))

        listOf(invented, repeated, missing, emptyList()).forEach {
            assertThat(rejection(body(items = it))).isEqualTo(AiDraftRejection.ITEMS_MISMATCH)
        }
        assertThat(rejection(body() - "items")).isEqualTo(AiDraftRejection.ITEMS_MISMATCH)
    }

    @Test
    fun `a roadmap whose ranks are not 1 to n without ties is ITEMS_MISMATCH`() {
        val tie = listOf(item("ID.GA-1-B", 1), item("PR.SD-5-B", 1))
        val gap = listOf(item("ID.GA-1-B", 1), item("PR.SD-5-B", 3))
        val unranked = listOf(item("ID.GA-1-B", 1), item("PR.SD-5-B", null))

        listOf(tie, gap, unranked).forEach {
            assertThat(rejection(body(items = it))).isEqualTo(AiDraftRejection.ITEMS_MISMATCH)
        }
    }

    @Test
    fun `an explanation with ranks is ITEMS_MISMATCH`() {
        assertThat(rejection(body(), EXPLANATION)).isEqualTo(AiDraftRejection.ITEMS_MISMATCH)
    }

    @Test
    fun `the rejection message never contains the draft text`() {
        val e = assertThrows<AiDraftRejectedException> {
            check(body(text = "s3cr3t draft", sources = listOf("s3cr3t source")))
        }
        assertThat(e.message).doesNotContain("s3cr3t")
    }

    @Test
    fun `the jar's known sources list holds the knowledge index references`() {
        val known = KnownSources.fromClasspath()
        assertThat(known.contains(REG)).isTrue()
        assertThat(known.contains(RJC)).isTrue()
        assertThat(known.contains("Lei 99/2099, art. 1.º")).isFalse()
    }

    @Test
    fun `references are normalised like the AI Service does`() {
        assertThat(normaliseReference("  Regulamento\n756/2026,   ART. 1.º ")).isEqualTo("regulamento 756/2026, art. 1.º")
    }

    private companion object {
        const val REG = "Regulamento 756/2026, art. 1.º"
        const val RJC = "DL 125/2025, art. 27.º"
    }
}
