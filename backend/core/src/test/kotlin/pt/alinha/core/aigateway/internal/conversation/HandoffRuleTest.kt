package pt.alinha.core.aigateway.internal.conversation

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * ADR 0018: asking for a person is decided by a rule, not by the AI. The same phrases are in the AI Service's
 * `tests/test_assistant.py` (`CORE_REQUESTS`, `CORE_ORDINARY`): keep the two lists in step.
 */
class HandoffRuleTest {
    @ParameterizedTest
    @ValueSource(
        strings = [
            "Quero falar com um consultor",
            "quero falar com a consultora",
            "Preciso de falar com uma pessoa, por favor",
            "Posso falar com um humano?",
            "gostava de falar com o meu consultor",
            "Quero um consultor",
            "preciso de um consultor para isto",
            "Quero atendimento humano",
            "Passa isto ao consultor",
            "passa a conversa para o consultor",
            "Passem-me para um consultor",
            "passa-me para uma pessoa",
            "Chama um consultor",
            "podem chamar o consultor?",
            "encaminha isto para a equipa de consultoria",
            "QUERO FALAR COM O CONSULTOR!",
            "Quero  falar   com um consultor, sff",
            "Quero falar com um técnico",
            "passa-me a alguém da equipa por favor",
            "passa isto à equipa",
            "transfere-me para um consultor",
            "Transfere a conversa para a equipa",
            "Quero falar com um consult",
            "Quero falat com cosultr",
            "quero falar com um consultro",
            "preciso de um consultr",
            "pasa a conversa para o consultor",
        ],
    )
    fun `asking for a person is recognised`(text: String) {
        assertThat(HandoffRule.asksForPerson(text)).describedAs(text).isTrue()
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "O que faz um consultor?",
            "O consultor pode ver os meus dados?",
            "Quem é o meu consultor?",
            "Devo falar com um consultor jurídico sobre a NIS2?",
            "Tenho de falar com um consultor antes de responder?",
            "O que é a NIS2 e a quem se aplica?",
            "Como passo a avaliação para o estado concluído?",
            "Quais são os prazos para notificar um incidente?",
            "falar com clientes sobre o incidente",
            "falar com a pessoa responsável",
            "passa a pessoa designada",
            "Quero uma consultoria",
            "quero um pacote de pessoal",
            "",
        ],
    )
    fun `an ordinary question is not a request`(text: String) {
        assertThat(HandoffRule.asksForPerson(text)).describedAs(text).isFalse()
    }
}
