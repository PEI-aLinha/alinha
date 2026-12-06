package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pt.alinha.core.aigateway.AiDraftItem
import pt.alinha.core.aigateway.AiDraftRejectedException
import pt.alinha.core.aigateway.AiDraftRejection
import pt.alinha.core.aigateway.AiTask
import pt.alinha.core.aigateway.AiTask.EXPLANATION
import pt.alinha.core.aigateway.AiTask.ROADMAP
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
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
    fun `the sources of a checked draft cannot be changed afterwards`() {
        val draft = check(body(text = "Fazer X [$REG; $RJC].", sources = listOf(REG, RJC)))

        assertThrows<UnsupportedOperationException> { (draft.sources as MutableList<String>).add("Lei 99/2099") }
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
    fun `a bracketed citation that is not one of the draft's sources is CITATION_NOT_A_SOURCE (alinha#237)`() {
        val madeUp = "Lei 99/2099, art. 1.º"
        assertThat(rejection(body(text = "Definir a política [$REG] e rever [$madeUp].")))
            .isEqualTo(AiDraftRejection.CITATION_NOT_A_SOURCE)
        // A known reference cited but not listed as a source is refused too: sources must say what the text cites.
        assertThat(rejection(body(text = "Definir a política [$REG] e rever [$RJC].")))
            .isEqualTo(AiDraftRejection.CITATION_NOT_A_SOURCE)
    }

    @Test
    fun `a checklist box in brackets is not a citation`() {
        val draft = check(body(text = "- [ ] Definir a política [$REG].\n- [x] Rever. - [X] Aprovar."))

        assertThat(draft.sources).containsExactly(REG)
    }

    @Test
    fun `a placeholder, a numbered note or a Markdown link in brackets is not a citation`() {
        val text = "Definir a política [$REG] de [Nome da empresa], ver nota [1] e o [guia](https://exemplo.pt/a_b)."

        assertThat(check(body(text = text)).sources).containsExactly(REG)
    }

    @Test
    fun `a made-up reference inside a group or beside a placeholder is still refused`() {
        listOf("[Nome da empresa; Lei 99/2099]", "[artigo 21.º da NIS2]", "[Anexo IV]").forEach { bracket ->
            assertThat(rejection(body(text = "Definir a política [$REG] de $bracket.")))
                .isEqualTo(AiDraftRejection.CITATION_NOT_A_SOURCE)
        }
    }

    @Test
    fun `a source cited only as a Markdown link text is not cited`() {
        assertThat(rejection(body(text = "Definir a política, ver [$REG](https://exemplo.pt).")))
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

        assertThat(check(body(text = text)).sources).containsExactly(REG)
    }

    @Test
    fun `a made-up reference as a Markdown link text is CITATION_NOT_A_SOURCE`() {
        val text = "Definir a política [$REG], conforme o [art. 99.º da Lei 99/2099](https://exemplo.pt)."

        assertThat(rejection(body(text = text))).isEqualTo(AiDraftRejection.CITATION_NOT_A_SOURCE)
    }

    @Test
    fun `a source as a Markdown link text, beside its bracketed citation, is accepted`() {
        val text = "Definir a política [$REG], ver o [$REG](https://exemplo.pt)."

        assertThat(check(body(text = text)).sources).containsExactly(REG)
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
