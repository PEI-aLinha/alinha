package pt.alinha.core.tenant.internal

import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`

class ConsultantsGroupInitializerTest {
    private val directory = mock(KeycloakIdentityDirectory::class.java)

    @Test
    fun `checks the group at startup when admin credentials are set`() {
        ConsultantsGroupInitializer(directory, IdentityProperties(clientSecret = "s3cret")).onReady()

        verify(directory).ensureConsultantsGroup()
    }

    @Test
    fun `skips the check without admin credentials`() {
        ConsultantsGroupInitializer(directory, IdentityProperties()).onReady()

        verifyNoInteractions(directory)
    }

    @Test
    fun `an unreachable identity provider does not stop startup`() {
        `when`(directory.ensureConsultantsGroup()).thenThrow(IllegalStateException("down"))

        ConsultantsGroupInitializer(directory, IdentityProperties(clientSecret = "s3cret")).onReady()
    }
}
