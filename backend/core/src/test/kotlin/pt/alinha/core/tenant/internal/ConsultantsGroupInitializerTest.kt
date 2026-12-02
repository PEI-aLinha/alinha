package pt.alinha.core.tenant.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension

@ExtendWith(OutputCaptureExtension::class)
class ConsultantsGroupInitializerTest {
    private val directory = mock(KeycloakIdentityDirectory::class.java)
    private val configured = ConsultantsGroupInitializer(directory, IdentityProperties(clientSecret = "s3cret"))

    @Test
    fun `checks the group when admin credentials are set`() {
        configured.check()

        verify(directory).ensureConsultantsGroup()
    }

    @Test
    fun `skips the check without admin credentials`() {
        ConsultantsGroupInitializer(directory, IdentityProperties()).check()

        verifyNoInteractions(directory)
    }

    @Test
    fun `a failed check is logged as an error with its cause, and not rethrown`(output: CapturedOutput) {
        `when`(directory.ensureConsultantsGroup()).thenThrow(IllegalStateException("identity provider down"))

        configured.check()

        assertThat(output.all)
            .contains("ERROR")
            .contains("Could not check the 'consultants' group")
            .contains("java.lang.IllegalStateException: identity provider down")
    }
}
