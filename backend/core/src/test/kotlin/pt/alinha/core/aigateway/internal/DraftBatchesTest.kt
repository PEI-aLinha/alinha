package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import pt.alinha.core.aigateway.AiDraft
import pt.alinha.core.aigateway.AiDraftItem
import java.time.Instant

class DraftBatchesTest {

    /** A roadmap body with one gap and one action per id, plus the other context keys the builder sends. */
    private fun bodyOf(ids: List<String>): Map<String, Any?> = mapOf(
        "task" to "roadmap",
        "context" to mapOf(
            "assessment" to mapOf("framework" to "nis2-qnrcs", "catalogueVersion" to 1),
            "gaps" to ids.map { mapOf("controlId" to it, "level" to "basic", "status" to "gap") },
            "actions" to ids.map { mapOf("id" to it, "title" to "Controlo $it", "status" to "gap") },
            "untrusted" to mapOf("profile" to listOf(mapOf("sector" to "saúde"))),
        ),
    )

    private fun ids(n: Int) = (1..n).map { "C-$it" }

    private fun contextOf(body: Map<String, Any?>) = body["context"] as Map<*, *>

    private fun actionIds(body: Map<String, Any?>) = (contextOf(body)["actions"] as List<*>).map { (it as Map<*, *>)["id"] }

    private fun gapIds(body: Map<String, Any?>) = (contextOf(body)["gaps"] as List<*>).map { (it as Map<*, *>)["controlId"] }

    @Test
    fun `25 actions are one batch, the same body`() {
        val body = bodyOf(ids(25))

        val batches = batchesOf(body)

        assertThat(batches).hasSize(1)
        assertSame(body, batches.single())
    }

    @Test
    fun `26 actions are two batches of 13`() {
        val batches = batchesOf(bodyOf(ids(26)))

        assertThat(batches.map { actionIds(it).size }).containsExactly(13, 13)
    }

    @Test
    fun `153 actions are 7 batches of 22,22,22,22,22,22,21 in order`() {
        val batches = batchesOf(bodyOf(ids(153)))

        assertThat(batches.map { actionIds(it).size }).containsExactly(22, 22, 22, 22, 22, 22, 21)
        assertThat(batches.flatMap { actionIds(it) }).isEqualTo(ids(153))
    }

    @Test
    fun `each batch carries only its own gaps and every other context key`() {
        val body = bodyOf(ids(60))

        val batches = batchesOf(body)

        assertThat(batches).hasSize(3)
        batches.forEach { batch ->
            assertThat(batch["task"]).isEqualTo("roadmap")
            assertThat(contextOf(batch).keys).containsExactly("assessment", "gaps", "actions", "untrusted")
            assertThat(contextOf(batch)["assessment"]).isEqualTo(contextOf(body)["assessment"])
            assertThat(contextOf(batch)["untrusted"]).isEqualTo(contextOf(body)["untrusted"])
            assertThat(gapIds(batch)).isEqualTo(actionIds(batch))
        }
    }

    private fun draft(
        ranks: List<Int?>,
        prefix: String,
        sources: List<String> = listOf("S-1"),
        generatedAt: Instant = Instant.parse("2026-12-01T10:00:00Z"),
    ) = AiDraft(
        text = "Texto $prefix",
        model = "stub-$prefix",
        promptVersion = "roadmap.v2",
        sources = sources,
        generatedAt = generatedAt,
        items = ranks.mapIndexed { i, rank -> AiDraftItem("$prefix-${i + 1}", rank, "Porque sim.", sources) },
    )

    @Test
    fun `merged offsets ranks by batch`() {
        val merged = merged(listOf(draft(listOf(1, 2), "a"), draft(listOf(1, 2, 3), "b")), ranked = true)

        assertThat(merged.items.map { it.rank }).containsExactly(1, 2, 3, 4, 5)
        assertThat(merged.items.map { it.actionId }).containsExactly("a-1", "a-2", "b-1", "b-2", "b-3")
        assertThat(merged.text).isEqualTo("Texto a\n\nTexto b")
        assertThat(merged.model).isEqualTo("stub-a")
        assertThat(merged.aiGenerated).isTrue()
        assertThat(merged.requiresHumanReview).isTrue()
    }

    @Test
    fun `merged keeps unranked items unranked`() {
        val merged = merged(listOf(draft(listOf(null, null), "a"), draft(listOf(null), "b")), ranked = false)

        assertThat(merged.items).hasSize(3).allMatch { it.rank == null }
    }

    @Test
    fun `merged unions sources and takes the latest generatedAt`() {
        val later = Instant.parse("2026-12-01T10:01:30Z")
        val merged = merged(
            listOf(
                draft(listOf(1), "a", sources = listOf("S-1", "S-2")),
                draft(listOf(1), "b", sources = listOf("S-2", "S-3"), generatedAt = later),
                draft(listOf(1), "c", sources = listOf("S-1")),
            ),
            ranked = true,
        )

        assertThat(merged.sources).containsExactly("S-1", "S-2", "S-3")
        assertThat(merged.generatedAt).isEqualTo(later)
    }

    @Test
    fun `a single draft is returned as is`() {
        val only = draft(listOf(1, 2), "a")

        assertSame(only, merged(listOf(only), ranked = true))
    }
}
