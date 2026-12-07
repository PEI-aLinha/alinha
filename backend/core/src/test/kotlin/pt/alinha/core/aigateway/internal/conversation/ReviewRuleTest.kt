package pt.alinha.core.aigateway.internal.conversation

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.junit.jupiter.api.Test

class ReviewRuleTest {
    @ParameterizedTest
    @ValueSource(
        strings = [
            "Faça um rascunho", "Preciso de uma POLÍTICA de passwords", "politica de backups", "Tivemos um incidente",
            "Como faço a notificação?", "notificacao à autoridade", "Devo avisar a cnpd?", "Um relatório anual",
            "relatorio de riscos",
        ],
    )
    fun `a request for a draft holds the reply`(question: String) {
        assertThat(ReviewRule.holdsReply(ConversationKind.QUESTION, question)).isTrue()
    }

    @Test
    fun `an informative question is not held`() {
        assertThat(ReviewRule.holdsReply(ConversationKind.QUESTION, "O que é a NIS2?")).isFalse()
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
}
