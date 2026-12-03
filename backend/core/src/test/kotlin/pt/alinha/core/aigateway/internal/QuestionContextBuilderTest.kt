package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.context.ApplicationEventPublisher
import org.springframework.transaction.support.TransactionOperations
import pt.alinha.core.aigateway.AiQuestionRequest
import pt.alinha.core.aigateway.UnknownControlException
import pt.alinha.core.compliance.CatalogueRegistry

/**
 * The page context of a question: framework and control id come from the page as typed fields, never from the
 * question's text, and the control's title and requirements are resolved from the catalogue.
 */
class QuestionContextBuilderTest {
    // Tests run from backend/core, so the repo's frameworks folder is two levels up.
    private val builder = QuestionContextBuilder(
        CatalogueRegistry("../../frameworks", ApplicationEventPublisher {}, TransactionOperations.withoutTransaction())
            .apply { onStartup() },
    )

    @Suppress("UNCHECKED_CAST")
    private fun pageOf(context: Map<String, Any?>) = context["page"] as Map<String, Any?>

    @Test
    fun `a control id adds its title and requirement text from the catalogue`() {
        val context = builder.build(AiQuestionRequest("Que obrigações legais tenho?", "nis2-qnrcs", "GR.CO-3-B"))

        val page = pageOf(context)
        assertThat((context["untrusted"] as Map<String, Any?>)["question"]).isEqualTo(listOf("Que obrigações legais tenho?"))
        assertThat(page["framework"]).isEqualTo("nis2-qnrcs")
        assertThat(page["controlId"]).isEqualTo("GR.CO-3-B")
        assertThat(page["controlTitle"]).isEqualTo("Conhecer as obrigações legais de cibersegurança")
        assertThat(page["requirements"] as List<String>).contains(
            "Os requisitos legais, regulamentares e contratuais para a cibersegurança, são compreendidos e geridos.",
        )
    }

    @Test
    fun `an unknown control id is refused`() {
        assertThrows<UnknownControlException> {
            builder.build(AiQuestionRequest("Que obrigações legais tenho?", "nis2-qnrcs", "XX-9"))
        }
    }

    @Test
    fun `an unknown framework is refused`() {
        assertThrows<UnknownControlException> {
            builder.build(AiQuestionRequest("Que obrigações legais tenho?", "nao-existe", "GR.CO-3-B"))
        }
    }

    @Test
    fun `a catalogue version is resolved from that version, not the newest`() {
        val context = builder.build(AiQuestionRequest("Que obrigações legais tenho?", "nis2-qnrcs", "GR.CO-3-B", 1))

        assertThat(pageOf(context)["controlTitle"]).isEqualTo("Conhecer as obrigações legais de cibersegurança")
    }

    @Test
    fun `an unknown catalogue version is refused`() {
        // `latest()` has every framework: resolving version 99 proves the requested version is the one looked up.
        assertThrows<UnknownControlException> {
            builder.build(AiQuestionRequest("Que obrigações legais tenho?", "nis2-qnrcs", "GR.CO-3-B", 99))
        }
    }

    @Test
    fun `a framework without a control sends no control ids and no requirements`() {
        val page = pageOf(builder.build(AiQuestionRequest("O que é o RGPD?", "nis2-qnrcs")))

        assertThat(page["framework"]).isEqualTo("nis2-qnrcs")
        assertThat(page.keys).doesNotContain("controlId", "controlTitle")
        assertThat(page["requirements"]).isEqualTo(emptyList<String>())
    }

    @Test
    fun `a question without a control sends no page ids`() {
        val page = pageOf(builder.build(AiQuestionRequest("O que é o RGPD?")))

        assertThat(page.keys).doesNotContain("framework", "controlId", "controlTitle")
        assertThat(page["requirements"]).isEqualTo(emptyList<String>())
    }
}
