package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import pt.alinha.core.aigateway.AiDraft
import java.time.Instant

class DraftSealsTest {
    private val seals = DraftSeals()
    private val draft = AiDraft("Texto [R]", "m", "roadmap.v1", listOf("R"), Instant.parse("2026-12-01T10:00:00Z"))

    @Test
    fun `a sealed draft is valid, an unsealed or edited one is not`() {
        val sealed = seals.seal(draft)

        assertThat(seals.valid(sealed)).isTrue()
        assertThat(seals.valid(draft)).isFalse()
        assertThat(seals.valid(sealed.copy(text = "Outro texto [R]"))).isFalse()
        assertThat(seals.valid(sealed.copy(sources = listOf("R", "S")))).isFalse()
        assertThat(seals.valid(draft.copy(seal = "00"))).isFalse()
    }

    @Test
    fun `another process's seal is not valid here`() {
        assertThat(seals.valid(DraftSeals().seal(draft))).isFalse()
    }
}
