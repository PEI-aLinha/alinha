package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pt.alinha.core.aigateway.AiDraftRejectedException
import pt.alinha.core.aigateway.AiDraftRejection
import tools.jackson.databind.json.JsonMapper
import java.time.Instant

class AiOutputChecksTest {
    private val checks = AiOutputChecks(
        AiContractValidator(JsonMapper.builder().build()),
        KnownSources(setOf(REG, RJC)),
    )

    private fun body(
        text: String = "Definir a política [$REG].",
        sources: List<String> = listOf(REG),
    ): Map<String, Any?> = mapOf(
        "text" to text,
        "model" to "fake/eu-model-1",
        "promptVersion" to "roadmap.v2",
        "sources" to sources,
        "generatedAt" to "2026-12-01T10:00:00Z",
        "aiGenerated" to true,
        "requiresHumanReview" to true,
    )

    private fun rejection(body: Map<String, Any?>) = assertThrows<AiDraftRejectedException> { checks.check(body) }

    @Test
    fun `a valid draft citing known sources becomes an AiDraft`() {
        val draft = checks.check(body() + ("tokensUsed" to 512)) // unknown response fields are ignored

        assertThat(draft.text).isEqualTo("Definir a política [$REG].")
        assertThat(draft.model).isEqualTo("fake/eu-model-1")
        assertThat(draft.promptVersion).isEqualTo("roadmap.v2")
        assertThat(draft.sources).containsExactly(REG)
        assertThat(draft.generatedAt).isEqualTo(Instant.parse("2026-12-01T10:00:00Z"))
        assertThat(draft.aiGenerated).isTrue()
        assertThat(draft.requiresHumanReview).isTrue()
    }

    @Test
    fun `aiGenerated missing or false is NOT_LABELLED`() {
        assertThat(rejection(body() - "aiGenerated").reason).isEqualTo(AiDraftRejection.NOT_LABELLED)
        assertThat(rejection(body() + ("aiGenerated" to false)).reason).isEqualTo(AiDraftRejection.NOT_LABELLED)
    }

    @Test
    fun `a body that breaks the contract is INVALID_FORMAT`() {
        assertThat(rejection(body() - "generatedAt").reason).isEqualTo(AiDraftRejection.INVALID_FORMAT)
        assertThat(rejection(body() + ("requiresHumanReview" to false)).reason).isEqualTo(AiDraftRejection.INVALID_FORMAT)
    }

    @Test
    fun `no sources is NO_SOURCES`() {
        assertThat(rejection(body(sources = emptyList())).reason).isEqualTo(AiDraftRejection.NO_SOURCES)
    }

    @Test
    fun `a source not in the known list is UNKNOWN_SOURCE`() {
        val madeUp = "Lei 99/2099, art. 1.º"
        assertThat(rejection(body(text = "Fazer X [$madeUp].", sources = listOf(madeUp))).reason)
            .isEqualTo(AiDraftRejection.UNKNOWN_SOURCE)
    }

    @Test
    fun `a bracketed citation that is not a known source is UNKNOWN_SOURCE even when sources lists only known ones`() {
        assertThat(rejection(body(text = "Definir a política [$REG] e rever [Lei 99/2099, art. 1.º].")).reason)
            .isEqualTo(AiDraftRejection.UNKNOWN_SOURCE)
    }

    private fun item(id: String, rank: Int = 1, sources: List<String> = listOf(REG)) =
        mapOf("actionId" to id, "rank" to rank, "rationale" to "Porque [$REG].", "sources" to sources)

    @Test
    fun `items become AiDraftItems and must be the requested actions, each once`() {
        val draft = checks.check(body() + ("items" to listOf(item("C-2"), item("C-1", 2))), setOf("C-1", "C-2"))

        assertThat(draft.items.map { it.actionId to it.rank }).containsExactly("C-2" to 1, "C-1" to 2)
        listOf(listOf(item("C-1")), listOf(item("C-1"), item("C-1")), listOf(item("C-1"), item("C-9"))).forEach {
            assertThat(assertThrows<AiDraftRejectedException> { checks.check(body() + ("items" to it), setOf("C-1", "C-2")) }.reason)
                .isEqualTo(AiDraftRejection.INVALID_FORMAT)
        }
    }

    @Test
    fun `an item citing an unknown source is UNKNOWN_SOURCE`() {
        val bad = item("C-1", sources = listOf("Lei 99/2099, art. 1.º"))

        assertThat(assertThrows<AiDraftRejectedException> { checks.check(body() + ("items" to listOf(bad)), setOf("C-1")) }.reason)
            .isEqualTo(AiDraftRejection.UNKNOWN_SOURCE)
    }

    @Test
    fun `a source the text does not cite in brackets is SOURCE_NOT_CITED`() {
        assertThat(rejection(body(text = "Definir a política, segundo o $REG.")).reason)
            .isEqualTo(AiDraftRejection.SOURCE_NOT_CITED)
    }

    @Test
    fun `a longer citation does not count for a shorter source`() {
        assertThat(rejection(body(text = "Ver [$RJC, n.º 1].", sources = listOf(RJC))).reason)
            .isEqualTo(AiDraftRejection.SOURCE_NOT_CITED)
    }

    @Test
    fun `a source cited inside a group like A semicolon B counts`() {
        val draft = checks.check(body(text = "Fazer X [$RJC; $REG].", sources = listOf(RJC, REG)))
        assertThat(draft.sources).containsExactly(RJC, REG)
    }

    @Test
    fun `case and spacing differences in source and citation are accepted`() {
        val draft = checks.check(body(text = "Fazer X [regulamento 756/2026,  art. 1.º].", sources = listOf("REGULAMENTO 756/2026, art. 1.º")))
        assertThat(draft.sources).containsExactly("REGULAMENTO 756/2026, art. 1.º")
    }

    @Test
    fun `the rejection message never contains the draft text`() {
        val e = rejection(body(text = "s3cr3t draft", sources = listOf("s3cr3t source")))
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
