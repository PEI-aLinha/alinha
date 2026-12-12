package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pt.alinha.core.aigateway.AiDraftRejectedException
import pt.alinha.core.aigateway.AiDraftRejection
import pt.alinha.core.aigateway.AiOrganizationSource
import tools.jackson.databind.json.JsonMapper

/** ADR 0017: an answer may cite the organization sections the request sent, and only those. */
class AiOutputChecksOrganizationTest {
    private val checks = AiOutputChecks(AiContractValidator(JsonMapper.builder().build()), KnownSources(setOf(RJC)))
    private val sent = mapOf("org:risks" to "Riscos")

    private fun body(text: String, sources: List<String> = emptyList(), organization: List<String> = emptyList()) = mapOf(
        "text" to text,
        "model" to "fake/eu-model-1",
        "promptVersion" to "question.v3",
        "sources" to sources,
        "organizationSources" to organization.map { mapOf("kind" to "organization", "id" to it, "label" to "Inventado") },
        "generatedAt" to "2026-12-07T10:00:00Z",
        "aiGenerated" to true,
        "requiresHumanReview" to true,
    )

    private fun rejection(body: Map<String, Any?>) =
        assertThrows<AiDraftRejectedException> { checks.check(body, allowNotAnswered = true, organizationSections = sent) }.reason

    @Test
    fun `a cited section the request sent is accepted, with the core's own label`() {
        val draft = checks.check(
            body("Trate o ransomware [org:risks] [$RJC].", listOf(RJC), listOf("org:risks")),
            allowNotAnswered = true,
            organizationSections = sent,
        )

        assertThat(draft.organizationSources).containsExactly(AiOrganizationSource("org:risks", "Riscos"))
        assertThat(draft.sources).containsExactly(RJC)
        assertThat(draft.provenance().sources).containsExactly(RJC, "org:risks")
    }

    @Test
    fun `an answer about the company only needs no legislation`() {
        val draft = checks.check(
            body("Tem 4 riscos [org:risks].", organization = listOf("org:risks")),
            allowNotAnswered = true,
            organizationSections = sent,
        )

        assertThat(draft.sources).isEmpty()
        assertThat(draft.organizationSources).hasSize(1)
    }

    @Test
    fun `an organization citation does not carry an uncited legal claim`() {
        assertThat(rejection(body("A NIS2 obriga a notificar em 24 horas [org:risks].", organization = listOf("org:risks"))))
            .isEqualTo(AiDraftRejection.LEGAL_CLAIM_NOT_CITED)
    }

    @Test
    fun `naming a law, thanking or pointing to a page is not a legal claim`() {
        listOf(
            "A vossa avaliação NIS2 vai em 51 de 207 perguntas.",
            "Para começar a avaliação da NIS2, abra a página Avaliação.",
            "De nada, obrigado eu. Obrigado a si.",
            "O prazo da ação ainda não foi definido; veja o plano em As minhas tarefas.",
        ).forEach { assertThat(makesUncitedLegalClaim(it)).describedAs(it).isFalse() }
    }

    @Test
    fun `an article, an obligation, a fine or a deadline is a legal claim`() {
        listOf(
            "O artigo 27 trata disso.",
            "Ver o art. 42.º.",
            "O DL 125/2025 aplica-se.",
            "O Decreto-Lei n.º 125/2025 aplica-se.",
            "Ver a Lei n.º 46/2018.",
            "É obrigatório notificar o CNCS.",
            "A empresa tem a obrigação de registar-se.",
            "A empresa está obrigada a notificar.",
            "A NIS2 exige um plano.",
            "A lei determina a notificação.",
            "Pode haver uma coima elevada.",
            "O prazo é de 24 horas.",
            "Tem de notificar em 72 horas.",
            "É proibido partilhar a palavra-passe.",
        ).forEach { assertThat(makesUncitedLegalClaim(it)).describedAs(it).isTrue() }
    }

    @Test
    fun `a section the request did not send is refused`() {
        assertThat(rejection(body("Os ativos [org:assets].", organization = listOf("org:assets"))))
            .isEqualTo(AiDraftRejection.UNKNOWN_SOURCE)
    }

    @Test
    fun `a listed section the text does not cite is refused`() {
        assertThat(rejection(body("Medidas [$RJC].", listOf(RJC), listOf("org:risks"))))
            .isEqualTo(AiDraftRejection.SOURCE_NOT_CITED)
    }

    @Test
    fun `an org citation that is not listed is refused`() {
        assertThat(rejection(body("Medidas [$RJC] e ativos [org:assets].", listOf(RJC))))
            .isEqualTo(AiDraftRejection.CITATION_NOT_A_SOURCE)
    }

    @Test
    fun `a not-answered reply with organization sources is refused`() {
        assertThat(rejection(body("Não sei.", organization = listOf("org:risks")) + ("notAnswered" to true)))
            .isEqualTo(AiDraftRejection.INVALID_FORMAT)
    }

    private companion object {
        const val RJC = "DL 125/2025, art. 27.º"
    }
}
