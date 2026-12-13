package pt.alinha.core.aigateway.internal.conversation

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import pt.alinha.core.aigateway.AnswerKind
import pt.alinha.core.aigateway.HandoffReason
import pt.alinha.core.aigateway.HandoffSignal
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/** ADR 0025: the core hands off by itself only when the signal fits the answer, and never for a pleasantry. */
class AutoHandoffRuleTest {
    private val question = "Quais são os prazos de notificação de incidentes?"

    @ParameterizedTest
    @ValueSource(strings = ["ok", "OK!", "sim", "não", "Olá", "Olá!", "Bom dia", "obrigado", "Obrigada!", "muito obrigado", "Está bem", "até logo", "a?", ""])
    fun `a greeting, thanks or a very short message never hands off`(text: String) {
        val signal = HandoffSignal(true, HandoffReason.LOW_CONFIDENCE)

        assertThat(AutoHandoffRule.reasonFor(text, signal, notAnswered = false, kind = AnswerKind.LEGAL)).isNull()
        assertThat(AutoHandoffRule.reasonFor(text, HandoffSignal(true, HandoffReason.OUT_OF_SCOPE), notAnswered = true, kind = null)).isNull()
    }

    @Test
    fun `a real question that starts politely is not a pleasantry`() {
        assertThat(AutoHandoffRule.isPleasantryOrTooShort("Olá, quais são as sanções da NIS2 para a minha empresa?")).isFalse()
    }

    @Test
    fun `out of scope hands off only for an actual non-answer`() {
        val signal = HandoffSignal(true, HandoffReason.OUT_OF_SCOPE)

        assertThat(AutoHandoffRule.reasonFor(question, signal, notAnswered = true, kind = null)).isEqualTo(HandoffReason.OUT_OF_SCOPE)
        assertThat(AutoHandoffRule.reasonFor(question, signal, notAnswered = false, kind = AnswerKind.GUIDANCE)).isNull()
    }

    @Test
    fun `low confidence hands off only for a legal answer`() {
        val signal = HandoffSignal(true, HandoffReason.LOW_CONFIDENCE)

        assertThat(AutoHandoffRule.reasonFor(question, signal, notAnswered = false, kind = AnswerKind.LEGAL)).isEqualTo(HandoffReason.LOW_CONFIDENCE)
        assertThat(AutoHandoffRule.reasonFor(question, signal, notAnswered = false, kind = AnswerKind.GUIDANCE)).isNull()
        assertThat(AutoHandoffRule.reasonFor(question, signal, notAnswered = true, kind = null)).isNull()
    }

    @Test
    fun `a withdrawn signal, a sensitive topic or a bare request flag never hands off by itself`() {
        assertThat(AutoHandoffRule.reasonFor(question, HandoffSignal(false, HandoffReason.LOW_CONFIDENCE), false, AnswerKind.LEGAL)).isNull()
        assertThat(AutoHandoffRule.reasonFor(question, HandoffSignal(true, HandoffReason.SENSITIVE_TOPIC), false, AnswerKind.LEGAL)).isNull()
        assertThat(AutoHandoffRule.reasonFor(question, HandoffSignal(true, HandoffReason.REQUESTED), false, AnswerKind.LEGAL, "Resposta.")).isNull()
        assertThat(AutoHandoffRule.reasonFor(question, null, true, null)).isNull()
    }

    @Test
    fun `a request hands off when the answer tells the person it does, unless it is only a pleasantry`() {
        val signal = HandoffSignal(true, HandoffReason.REQUESTED)
        val told = "Vou passar a conversa à equipa de consultoria; vão responder-lhe aqui no chat."
        assertThat(AutoHandoffRule.reasonFor("Quero falat com cosultr", signal, false, AnswerKind.GUIDANCE, told)).isEqualTo(HandoffReason.REQUESTED)
        assertThat(AutoHandoffRule.reasonFor("Quero falat com cosultr", signal, false, AnswerKind.GUIDANCE, "Posso passar a conversa à equipa.")).isNull()
        assertThat(AutoHandoffRule.reasonFor("Quero falat com cosultr", signal, false, AnswerKind.GUIDANCE)).isNull()
        assertThat(AutoHandoffRule.reasonFor("obrigado", signal, false, null, told)).isNull()
        assertThat(AutoHandoffRule.reasonFor("Quero falat com cosultr", HandoffSignal(false, HandoffReason.REQUESTED), false, null, told)).isNull()
    }

    @Test
    fun `the automatic notice differs from the requested one`() {
        assertThat(ConversationHandoffs.AUTO_NOTICE).isNotEqualTo(ConversationHandoffs.REQUESTED_NOTICE)
        assertThat(ConversationHandoffs.AUTO_NOTICE).startsWith("Não consegui responder a isto com segurança.")
    }

    @Test
    fun `two messages written in one request keep their order even when the clock has sub-microsecond digits`() {
        val clock = Clock.fixed(Instant.parse("2026-12-12T10:00:00.123456789Z"), ZoneOffset.UTC)

        val question = clock.now()
        val reply = question.tick()
        val notice = question.tick(2)

        assertThat(question.nano % 1_000).isZero()
        assertThat(listOf(question, reply, notice)).isSorted().doesNotHaveDuplicates()
        assertThat(ChronoUnit.MICROS.between(question, notice)).isEqualTo(2)
        // What the database stores (microseconds) does not collapse them.
        assertThat(listOf(question, reply, notice).map { it.truncatedTo(ChronoUnit.MICROS) }).doesNotHaveDuplicates()
    }
}
