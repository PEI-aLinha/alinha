package pt.alinha.core.aigateway.internal.conversation

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import pt.alinha.core.access.internal.CorePermissions

/** The core owns the conversation permissions (#350, ADR 0016): everyone their own, only the consultant reviews. */
class ConversationPermissionsTest {
    @Test
    fun `every organization role reads and writes conversations, only the consultant reviews`() {
        listOf("consultant", "responsible", "analyst").forEach { role ->
            assertThat(CorePermissions.BY_ROLE.getValue(role)).contains("conversation:read", "conversation:write")
        }
        assertThat(CorePermissions.BY_ROLE.filterValues { "conversation:review" in it }.keys).containsExactly("consultant")
    }
}
