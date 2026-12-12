package pt.alinha.core.aigateway.internal.conversation

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import pt.alinha.core.aigateway.AssistantActionKind
import pt.alinha.core.aigateway.ProposedAction
import pt.alinha.core.aigateway.ProposedDetail
import pt.alinha.core.aigateway.ProposedField
import pt.alinha.core.aigateway.ProposedOption
import pt.alinha.core.aigateway.ProposedPersonalField
import pt.alinha.core.aigateway.ProposedRequest
import java.util.UUID

/** The stored form of a reply's proposed actions: what the card shows is stored with them. */
class StoredActionsTest {
    private val action = ProposedAction(
        UUID.randomUUID(), "invite-analyst", AssistantActionKind.WRITE, "Convidar", "Convidar um colega.", emptyMap(),
        listOf("email"), null, ProposedRequest("POST", "/organization/invitations", emptyMap()),
        details = listOf(ProposedDetail("Criticidade", "Alta")),
        personalFields = listOf(ProposedPersonalField("email", "E-mail do colega")),
        fields = listOf(
            ProposedField("type", "Tipo", "enum", true, "server", listOf(ProposedOption("server", "Servidor"))),
            ProposedField("likelihood", "Probabilidade", "integer", true, null, minimum = 1, maximum = 5),
        ),
    )

    @Test
    fun `the details and personal fields survive a round trip`() {
        val back = StoredActions.read(StoredActions.write(listOf(action))).single()

        assertThat(back).isEqualTo(action)
    }

    @Test
    fun `an action stored before the card showed labels reads with none`() {
        val old = """[{"id":"${action.id}","actionId":"x","kind":"navigate","title":"T","summary":"S","params":{},"personalParams":[],""" +
            """"route":"risks","request":null,"state":"pending"}]"""

        val read = StoredActions.read(old).single()

        assertThat(read.details).isEmpty()
        assertThat(read.personalFields).isEmpty()
        assertThat(read.fields).isEmpty()
        assertThat(read.route).isEqualTo("risks")
    }

    @Test
    fun `whether the assistant may continue after a card survives a round trip, and an old card cannot`() {
        val available = action.copy(continuation = pt.alinha.core.aigateway.ProposedContinuation.AVAILABLE)

        val back = StoredActions.read(StoredActions.write(listOf(available))).single()
        val old = StoredActions.read(
            """[{"id":"${action.id}","actionId":"x","kind":"navigate","title":"T","summary":"S","params":{},"personalParams":[],"route":"risks","request":null,"state":"executed"}]""",
        ).single()

        assertThat(back.continuation).isEqualTo(pt.alinha.core.aigateway.ProposedContinuation.AVAILABLE)
        assertThat(ProposedActionView.of(back).canContinue).isTrue()
        assertThat(old.continuation).isEqualTo(pt.alinha.core.aigateway.ProposedContinuation.NONE)
        assertThat(ProposedActionView.of(old).canContinue).isFalse()
    }

    @Test
    fun `the view carries the details and personal fields to the card`() {
        val view = ProposedActionView.of(action)

        assertThat(view.details).containsExactly(ProposedDetailView("Criticidade", "Alta"))
        assertThat(view.personalFields).containsExactly(PersonalFieldView("email", "E-mail do colega"))
    }
}
