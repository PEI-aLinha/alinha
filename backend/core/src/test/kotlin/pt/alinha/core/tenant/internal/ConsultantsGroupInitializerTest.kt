package pt.alinha.core.tenant.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.boot.health.contributor.Status
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension

@ExtendWith(OutputCaptureExtension::class)
class ConsultantsGroupInitializerTest {
    private val directory = mock(KeycloakIdentityDirectory::class.java)
    private val health = ConsultantsGroupHealth()
    private val configured = ConsultantsGroupInitializer(directory, IdentityProperties(clientSecret = "s3cret"), health)

    @Test
    fun `checks the group when admin credentials are set`() {
        configured.check()

        verify(directory).ensureConsultantsGroup()
        assertThat(health.health().status).isEqualTo(Status.UP)
    }

    @Test
    fun `health is down while the group is missing and cannot be created, and up once it is back`() {
        doThrow(ConsultantsGroupMissingException("consultants", "could not be created"))
            .doNothing()
            .`when`(directory).ensureConsultantsGroup()

        configured.check()
        assertThat(health.health().status).isEqualTo(Status.DOWN)

        configured.check()
        assertThat(health.health().status).isEqualTo(Status.UP)
    }

    @Test
    fun `skips the check without admin credentials`() {
        ConsultantsGroupInitializer(directory, IdentityProperties(), health).check()

        verifyNoInteractions(directory)
        assertThat(health.health().status).isEqualTo(Status.UNKNOWN)
    }

    @Test
    fun `a failed check is logged as an error with its cause, and not rethrown`(output: CapturedOutput) {
        `when`(directory.ensureConsultantsGroup()).thenThrow(IllegalStateException("identity provider down"))

        configured.check()

        assertThat(health.health().status).isEqualTo(Status.UNKNOWN)
        assertThat(output.all)
            .contains("ERROR")
            .contains("Could not check the 'consultants' group")
            .contains("java.lang.IllegalStateException: identity provider down")
    }
}
