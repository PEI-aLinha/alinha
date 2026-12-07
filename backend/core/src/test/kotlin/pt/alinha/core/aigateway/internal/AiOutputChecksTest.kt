package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pt.alinha.core.aigateway.AiDraftRejectedException
import pt.alinha.core.aigateway.AiDraftRejection
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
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
        assertThrows<AiDraftRejectedException> { checks.check(body, allowNotAnswered = allowNotAnswered) }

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
    fun `the sources of a checked draft cannot be changed afterwards`() {
        val draft = checks.check(body(text = "Fazer X [$REG; $RJC].", sources = listOf(REG, RJC)))

        assertThrows<UnsupportedOperationException> { (draft.sources as MutableList<String>).add("Lei 99/2099") }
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
    fun `a free-text draft with no sources is NO_SOURCES`() {
        assertThat(rejection(body(sources = emptyList())).reason).isEqualTo(AiDraftRejection.NO_SOURCES)
    }

    @Test
    fun `a source not in the known list is UNKNOWN_SOURCE`() {
        val madeUp = "Lei 99/2099, art. 1.º"
        assertThat(rejection(body(text = "Fazer X [$madeUp].", sources = listOf(madeUp))).reason)
            .isEqualTo(AiDraftRejection.UNKNOWN_SOURCE)
    }

    @Test
    fun `a bracketed citation that is not one of the draft's sources is CITATION_NOT_A_SOURCE (alinha#237)`() {
        val madeUp = "Lei 99/2099, art. 1.º"
        assertThat(rejection(body(text = "Definir a política [$REG] e rever [$madeUp].")).reason)
            .isEqualTo(AiDraftRejection.CITATION_NOT_A_SOURCE)
        // A known reference cited but not listed as a source is refused too: sources must say what the text cites.
        assertThat(rejection(body(text = "Definir a política [$REG] e rever [$RJC].")).reason)
            .isEqualTo(AiDraftRejection.CITATION_NOT_A_SOURCE)
    }

    @Test
    fun `a checklist box in brackets is not a citation`() {
        val draft = checks.check(body(text = "- [ ] Definir a política [$REG].\n- [x] Rever. - [X] Aprovar."))

        assertThat(draft.sources).containsExactly(REG)
    }

    @Test
    fun `a placeholder, a numbered note or a Markdown link in brackets is not a citation`() {
        val text = "Definir a política [$REG] de [Nome da empresa], ver nota [1] e o [guia](https://exemplo.pt/a_b)."

        assertThat(checks.check(body(text = text)).sources).containsExactly(REG)
    }

    @Test
    fun `a made-up reference inside a group or beside a placeholder is still refused`() {
        listOf("[Nome da empresa; Lei 99/2099]", "[artigo 21.º da NIS2]", "[Anexo IV]").forEach { bracket ->
            assertThat(rejection(body(text = "Definir a política [$REG] de $bracket.")).reason)
                .isEqualTo(AiDraftRejection.CITATION_NOT_A_SOURCE)
        }
    }

    @Test
    fun `a source cited only as a Markdown link text is not cited`() {
        assertThat(rejection(body(text = "Definir a política, ver [$REG](https://exemplo.pt).")).reason)
            .isEqualTo(AiDraftRejection.SOURCE_NOT_CITED)
    }

    @Test
    fun `only citations with an act number, an article or an annex look like references`() {
        listOf(
            "lei 99/2099", "dl 125/2025", "decreto-lei n.º 125/2025", "regulamento (ue) 2016/679",
            "diretiva (ue) 2022/2555", "lei n.º 46/2018", "art. 5.º", "artigos 3.º e 4.º", "anexo i",
        ).forEach {
            assertThat(looksLikeReference(it)).isTrue()
        }
        listOf(
            "1", "nome da empresa", "", "x", "parte 2", "partes interessadas",
            "até 06/2026", "prazo: 03/2027", "12/2026", "concluir em 1/2027", "revisão 2025/2026",
        ).forEach {
            assertThat(looksLikeReference(it)).isFalse()
        }
    }

    private fun item(id: String, rank: Int? = 1, sources: List<String> = listOf(REG), rationale: String = "Porque [$REG].") =
        mapOf("actionId" to id, "rank" to rank, "rationale" to rationale, "sources" to sources).filterValues { it != null }

    private fun itemsRejection(items: List<Map<String, Any?>>, actionIds: List<String>, ranked: Boolean = true) =
        assertThrows<AiDraftRejectedException> { checks.check(body() + ("items" to items), actionIds, ranked) }.reason

    @Test
    fun `items become AiDraftItems`() {
        val draft = checks.check(body() + ("items" to listOf(item("C-2"), item("C-1", 2))), listOf("C-1", "C-2"))

        assertThat(draft.items.map { it.actionId to it.rank }).containsExactly("C-2" to 1, "C-1" to 2)
    }

    @Test
    fun `items must be the requested actions, each once`() {
        listOf(listOf(item("C-1")), listOf(item("C-1"), item("C-1", 2)), listOf(item("C-1"), item("C-9", 2))).forEach {
            assertThat(itemsRejection(it, listOf("C-1", "C-2"))).isEqualTo(AiDraftRejection.INVALID_FORMAT)
        }
        // Invented items are refused even when no action was sent.
        assertThat(itemsRejection(listOf(item("C-9")), emptyList())).isEqualTo(AiDraftRejection.INVALID_FORMAT)
    }

    @Test
    fun `a free-text draft must have no items`() {
        val e = assertThrows<AiDraftRejectedException> { checks.check(body() + ("items" to listOf(item("C-1")))) }

        assertThat(e.reason).isEqualTo(AiDraftRejection.INVALID_FORMAT)
    }

    @Test
    fun `a structured draft, ranked or not, may cite no source`() {
        val text = "Roteiro sem legislação aplicável [Nome da empresa]."
        listOf(true to 1, false to null).forEach { (ranked, rank) ->
            val items = listOf(item("C-1", rank, sources = emptyList(), rationale = "Fora da legislação da plataforma."))

            val draft = checks.check(body(text = text, sources = emptyList()) + ("items" to items), listOf("C-1"), ranked)

            assertThat(draft.sources).isEmpty()
            assertThat(draft.items).hasSize(1)
        }
    }

    @Test
    fun `a rationale may hold a date or a placeholder in brackets`() {
        val items = listOf(item("C-1", rationale = "Porque [$REG], [até 06/2026], para [Nome da empresa]."))

        assertThat(checks.check(body() + ("items" to items), listOf("C-1")).items).hasSize(1)
    }

    @Test
    fun `a structured draft with no sources still may not cite a reference`() {
        val items = listOf(item("C-1", sources = emptyList(), rationale = "Porque [$REG]."))

        val e = assertThrows<AiDraftRejectedException> {
            checks.check(body(text = "Roteiro.", sources = emptyList()) + ("items" to items), listOf("C-1"))
        }

        assertThat(e.reason).isEqualTo(AiDraftRejection.CITATION_NOT_A_SOURCE)
    }

    @Test
    fun `a ranked answer needs the ranks 1 to n without ties, an unranked one none`() {
        val ids = listOf("C-1", "C-2")
        assertThat(itemsRejection(listOf(item("C-1"), item("C-2")), ids)).isEqualTo(AiDraftRejection.INVALID_FORMAT)
        assertThat(itemsRejection(listOf(item("C-1"), item("C-2", 3)), ids)).isEqualTo(AiDraftRejection.INVALID_FORMAT)
        assertThat(itemsRejection(listOf(item("C-1"), item("C-2", null)), ids)).isEqualTo(AiDraftRejection.INVALID_FORMAT)
        assertThat(itemsRejection(listOf(item("C-1")), listOf("C-1"), ranked = false)).isEqualTo(AiDraftRejection.INVALID_FORMAT)
        assertThat(checks.check(body() + ("items" to listOf(item("C-1", null))), listOf("C-1"), ranked = false).items)
            .hasSize(1)
    }

    @Test
    fun `an item source or a reference in a rationale outside the draft's sources is CITATION_NOT_A_SOURCE`() {
        listOf(
            item("C-1", sources = listOf("Lei 99/2099, art. 1.º")),
            item("C-1", sources = listOf(RJC)),
            item("C-1", rationale = "Porque [Lei 99/2099, art. 1.º]."),
            item("C-1", rationale = "Porque [$REG], ver o [art. 99.º da Lei 99/2099](https://exemplo.pt)."),
        ).forEach {
            assertThat(itemsRejection(listOf(it), listOf("C-1"))).isEqualTo(AiDraftRejection.CITATION_NOT_A_SOURCE)
        }
    }

    @Test
    fun `a very long bracket is checked in linear time`() {
        val long = "lei " + "1 ".repeat(50_000) + "x"

        assertTimeoutPreemptively(Duration.ofSeconds(2)) {
            assertThat(looksLikeReference(long)).isFalse()
            assertThat(looksLikeReference("lei " + "a".repeat(50_000) + " 46/2018")).isFalse()
        }
    }

    @Test
    fun `a bracketed date such as a deadline is not a citation`() {
        val text = "Definir a política [$REG] [até 06/2026] e rever [prazo: 03/2027]."

        assertThat(checks.check(body(text = text)).sources).containsExactly(REG)
    }

    @Test
    fun `a made-up reference as a Markdown link text is CITATION_NOT_A_SOURCE`() {
        val text = "Definir a política [$REG], conforme o [art. 99.º da Lei 99/2099](https://exemplo.pt)."

        assertThat(rejection(body(text = text)).reason).isEqualTo(AiDraftRejection.CITATION_NOT_A_SOURCE)
    }

    @Test
    fun `a source as a Markdown link text, beside its bracketed citation, is accepted`() {
        val text = "Definir a política [$REG], ver o [$REG](https://exemplo.pt)."

        assertThat(checks.check(body(text = text)).sources).containsExactly(REG)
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

        assertThat(e.reason).isEqualTo(AiDraftRejection.CITATION_NOT_A_SOURCE)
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
