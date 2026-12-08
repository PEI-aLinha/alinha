package pt.alinha.core.aigateway.internal.conversation

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class ReviewRuleTest {
    @ParameterizedTest
    @ValueSource(
        strings = [
            "Faça um rascunho", "Preciso de uma POLÍTICA de passwords", "Escreve uma minuta para a CNPD",
            "escreva uma carta à autoridade", "Prepara a comunicação à CNPD sobre o incidente",
            "Redige a notificação do incidente", "Elabora um plano de resposta a incidentes",
            "Cria um modelo de política de backups", "Dá-me um template de aviso aos clientes",
            "Podes escrever o relatório anual?", "Consegue preparar-me um procedimento de cópias?", "Escreve-me uma carta à CNPD sobre a violação.",
            "draft a breach notice", "Draft a policy for passwords", "Write an incident report for the regulator",
            "Can you prepare a letter to the CNPD?", "give me an email to send to our customers",
            "Quero um documento com as regras de acesso", "Uma minuta, por favor",
            // Wordings the reviews found getting past an earlier list (PR #353).
            "Como seria uma política de palavras-passe para nós?", "Que texto devo enviar à CNPD?",
            "Podes dar-me um exemplo de carta à CNPD?", "Escreve um memorando para a equipa",
            "Prepara um ofício à autoridade", "Faz a ata da reunião", "Ajuda com a política de passwords",
            "Redacta a comunicação aos clientes", "Help me with a breach notification",
            "Give me an example of a privacy notice",
        ],
    )
    fun `a request to write a document holds the reply`(question: String) {
        assertThat(ReviewRule.holdsReply(ConversationKind.QUESTION, question)).isTrue()
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "O que é a NIS2?", "Quando tenho de fazer a notificação de um incidente?", "o que é um incidente?",
            "Tivemos um incidente, o que diz a lei?", "Qual a política de retenção do RGPD?",
            "O que diz a política de segurança que já temos?", "Quem recebe o relatório anual?",
            "Que prazo tem a notificação à CNPD?", "What does NIS2 say about incident reports?",
            "Como faço a gestão de riscos?",
        ],
    )
    fun `an informative question is not held, even when it names a document`(question: String) {
        assertThat(ReviewRule.holdsReply(ConversationKind.QUESTION, question)).isFalse()
    }

    @ParameterizedTest
    @ValueSource(strings = ["faz isso", "Agora em formato formal", "sim, avança", "mais curto"])
    fun `a follow-up to a draft request is held too`(followUp: String) {
        assertThat(ReviewRule.holdsReply(ConversationKind.QUESTION, followUp, "Escreve uma carta à CNPD")).isTrue()
        assertThat(ReviewRule.holdsReply(ConversationKind.QUESTION, followUp, "O que é a NIS2?")).isFalse()
    }

    @Test
    fun `every reply of a policy draft is held`() {
        assertThat(ReviewRule.holdsReply(ConversationKind.POLICY_DRAFT, "Temos 12 pessoas.")).isTrue()
    }

    @Test
    fun `the topic is the start of the first question, cut with an ellipsis`() {
        assertThat(Topics.fromQuestion("  Curta  ")).isEqualTo("Curta")
        val long = "Quais são as obrigações da minha empresa na NIS2?"
        assertThat(Topics.fromQuestion(long)).isEqualTo(long.take(34).trimEnd() + "…")
        assertThat(Topics.fromQuestion(long).length).isLessThanOrEqualTo(Topics.MAX_TOPIC)
    }

    @Test
    fun `hostile text is checked in linear time (no ReDoS)`() {
        val hostile = "escreve " + "a-'-".repeat(20_000) + "!" + " x".repeat(5_000)
        val started = System.nanoTime()

        ReviewRule.isDraftRequest(hostile)

        assertThat(System.nanoTime() - started).isLessThan(2_000_000_000L)
    }

    @Test
    fun `while waiting for review, a follow-up to the held draft request is held after an ordinary question`() {
        assertThat(
            ReviewRule.holdsReply(ConversationKind.QUESTION, "Agora mais curto.", "Obrigado.", awaitingReviewOf = "Escreve uma carta"),
        ).isTrue()
        assertThat(ReviewRule.holdsReply(ConversationKind.QUESTION, "Agora mais curto.", "Obrigado.")).isFalse()
    }

    /**
     * The question rule fails open on wording it does not list (another language, a typo); the reply check is the
     * backstop for those, whatever was asked.
     */
    @Test
    fun `a wording the question rule does not know is left to the reply check`() {
        assertThat(ReviewRule.holdsReply(ConversationKind.QUESTION, "Schreib einen Brief an die Behörde")).isFalse()
        assertThat(ReviewRule.looksLikeDocument("Sehr geehrte Damen und Herren,\n\n[Nome da empresa]")).isTrue()
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "## Política de palavras-passe\n\n1. Objetivo", "# Plano de resposta", "Exmos. Senhores,\n\nVimos por este meio",
            "Assunto: Notificação de incidente", "Texto.\n\nCom os melhores cumprimentos,\nA Direção",
            "Assinado por [Nome do responsável] em [Data]", "Dear Sir or Madam,\nWe write to", "Texto.\nBest regards,",
        ],
    )
    fun `a reply shaped like a document is one`(reply: String) {
        assertThat(ReviewRule.looksLikeDocument(reply)).isTrue()
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "A NIS2 aplica-se a entidades essenciais e importantes [Diretiva (UE) 2022/2555, art. 3.º].",
            "Tem de:\n1. Notificar em 24 horas [DL 125/2025, art. 27.º]\n2. Enviar o relatório final em 30 dias.",
            "- Gestão de riscos [NIS2 art. 21]\n- Notificação de incidentes [NIS2 art. 23]",
            "Não tenho essa informação na legislação de referência da plataforma. Pergunte à equipa de consultoria.",
        ],
    )
    fun `an ordinary answer, lists and citations included, is not a document`(reply: String) {
        assertThat(ReviewRule.looksLikeDocument(reply)).isFalse()
    }

    @Test
    fun `a hostile reply is checked in linear time (no ReDoS)`() {
        val hostile = "#".repeat(6) + " ".repeat(50_000) + "\n" + "[" + "nome".repeat(20_000) + "\n" + "x ".repeat(50_000)
        val started = System.nanoTime()

        ReviewRule.looksLikeDocument(hostile)

        assertThat(System.nanoTime() - started).isLessThan(2_000_000_000L)
    }
}
