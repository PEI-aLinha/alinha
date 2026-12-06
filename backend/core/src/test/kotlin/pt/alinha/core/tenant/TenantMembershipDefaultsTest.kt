package pt.alinha.core.tenant

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import pt.alinha.pluginapi.TenantId
import java.util.UUID

class TenantMembershipDefaultsTest {
    /** A test double written before previewForCurrentUser existed, as plugins have. */
    private class OlderDouble : TenantMembership {
        override fun invite(email: String): IssuedInvitation = error("unused")
        override fun pendingInvitations(): List<PendingInvitation> = emptyList()
        override fun revokeInvitation(invitationId: UUID) = Unit
        override fun acceptForCurrentUser(token: String): TenantId = error("unused")
        override fun members(): List<TenantMember> = emptyList()
        override fun removeAnalyst(subject: String) = Unit
    }

    @Test
    fun `a double without previewForCurrentUser refuses it and never runs the read`() {
        var ran = false

        val error = assertThrows<UnsupportedOperationException> { OlderDouble().previewForCurrentUser("token") { ran = true } }

        assertThat(error).hasMessageContaining("OlderDouble")
        assertThat(ran).isFalse()
    }
}
