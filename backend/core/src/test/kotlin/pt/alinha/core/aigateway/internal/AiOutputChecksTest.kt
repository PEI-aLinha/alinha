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

    private fun rejection(body: Map<String, Any?>, allowNotAnswered: Boolean = true) =
        assertThrows<AiDraftRejectedException> { checks.check(body, allowNotAnswered) }

    @Test
    fun `a valid draft citing known sources becomes an AiDraft`() {
        val draft = checks.check(body() + ("tokensUsed" to 512), allowNotAnswered = false) // unknown response fields are ignored

        assertThat(draft.text).isEqualTo("Definir a política [$REG].")
        assertThat(draft.model).isEqualTo("fake/eu-model-1")
        assertThat(draft.promptVersion).isEqualTo("roadmap.v2")
        assertThat(draft.sources).containsExactly(REG)
        assertThat(draft.generatedAt).isEqualTo(Instant.parse("2026-12-01T10:00:00Z"))
        assertThat(draft.aiGenerated).isTrue()
        assertThat(draft.requiresHumanReview).isTrue()
        assertThat(draft.notAnswered).isFalse()
    }

    @Test
    fun `a not answered draft with no sources passes and keeps its own text`() {
        val text = "Não tenho essa informação na legislação de referência da plataforma. Pergunte à equipa de consultoria."

        val draft = checks.check(body(text = text, sources = emptyList()) + ("notAnswered" to true), allowNotAnswered = true)

        assertThat(draft.notAnswered).isTrue()
        assertThat(draft.text).isEqualTo(text)
        assertThat(draft.sources).isEmpty()
    }

    @Test
    fun `a not answered draft with sources is INVALID_FORMAT`() {
        assertThat(rejection(body() + ("notAnswered" to true)).reason).isEqualTo(AiDraftRejection.INVALID_FORMAT)
    }

    @Test
    fun `a not answered draft with a blank text is INVALID_FORMAT`() {
        assertThat(rejection(body(text = " ", sources = emptyList()) + ("notAnswered" to true)).reason)
            .isEqualTo(AiDraftRejection.INVALID_FORMAT)
    }

    @Test
    fun `a roadmap draft cannot use the not answered escape hatch`() {
        // Only a question has a "not answered" outcome: on the roadmap path a source-less draft stays a failure.
        val e = rejection(body(sources = emptyList()) + ("notAnswered" to true), allowNotAnswered = false)

        assertThat(e.reason).isEqualTo(AiDraftRejection.NO_SOURCES)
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
    fun `a bracketed citation that is not a source is rejected on the question task`() {
        val invented = "Lei 99/2099, artigo 1.º"

        val e = rejection(body(text = "Adote medidas [$REG] e também [$invented].", sources = listOf(REG)))

        assertThat(e.reason).isEqualTo(AiDraftRejection.SOURCE_NOT_CITED)
    }

    @Test
    fun `a source cited inside a group like A semicolon B counts`() {
        val draft = checks.check(body(text = "Fazer X [$RJC; $REG].", sources = listOf(RJC, REG)), allowNotAnswered = false)
        assertThat(draft.sources).containsExactly(RJC, REG)
    }

    @Test
    fun `case and spacing differences in source and citation are accepted`() {
        val draft = checks.check(
            body(text = "Fazer X [regulamento 756/2026,  art. 1.º].", sources = listOf("REGULAMENTO 756/2026, art. 1.º")),
            allowNotAnswered = false,
        )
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
