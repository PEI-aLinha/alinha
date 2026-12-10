package pt.alinha.core.aigateway.internal.conversation

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** RF23: the policies the assistant can draft come from `contracts/assistant/policies.v1.yaml`, shipped in the jar. */
class PolicyCatalogueTest {
    private val catalogue = PolicyCatalogue()

    @Test
    fun `the shipped catalogue has the four MVP policies, each with its questions and legislation`() {
        assertThat(catalogue.all().map { it.id })
            .containsExactly("backup", "access-control", "incident-response", "awareness-training")
        catalogue.all().forEach {
            assertThat(it.title).isNotBlank()
            assertThat(it.legislation).isNotEmpty()
            assertThat(it.questions).isNotEmpty().hasSizeLessThanOrEqualTo(10)
        }
        assertThat(catalogue.maxAnswerLength).isEqualTo(500)
    }

    @Test
    fun `a policy is found by id and an unknown one is not`() {
        assertThat(catalogue.find("backup")!!.questions.map { it.id }).contains("data", "frequency")
        assertThat(catalogue.find("nope")).isNull()
    }
}
