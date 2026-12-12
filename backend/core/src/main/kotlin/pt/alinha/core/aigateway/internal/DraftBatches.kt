package pt.alinha.core.aigateway.internal

import pt.alinha.core.aigateway.AiDraft

/**
 * The most actions one request to the AI Service carries when the gateway splits a draft. Well under the AI Service's
 * [MAX_ACTIONS]: the LLM's time grows with the actions, and a batch of 25 answers within its timeout. The AI ranks
 * within a batch only: the order across batches is the input order (catalogue level, then catalogue order), not the
 * AI's.
 */
internal const val ACTIONS_PER_BATCH = 25

/**
 * The most actions one draft may have in all ([ACTIONS_PER_BATCH] times 8 batches). Every batch runs at the same
 * time, so the whole draft still ends within one read timeout. Checked before any call or queueing.
 */
internal const val MAX_DRAFT_ACTIONS = 200

/**
 * [body] split into one body per batch of at most [ACTIONS_PER_BATCH] actions, in `context.actions`' order (the
 * Compliance Engine's level order). The batch sizes differ by at most one, earlier batches the larger. Each batch keeps
 * every other key of the context; `gaps` holds only the gaps of that batch's actions (a gap's `controlId` is its
 * action's id). Up to [ACTIONS_PER_BATCH] actions, [body] itself is the only batch.
 */
internal fun batchesOf(body: Map<String, Any?>): List<Map<String, Any?>> {
    val context = body["context"] as? Map<*, *> ?: return listOf(body)
    val actions = context["actions"] as? List<*> ?: return listOf(body)
    if (actions.size <= ACTIONS_PER_BATCH) return listOf(body)

    val count = (actions.size + ACTIONS_PER_BATCH - 1) / ACTIONS_PER_BATCH
    val size = actions.size / count
    val larger = actions.size % count // the first `larger` batches take one action more
    val gaps = context["gaps"] as? List<*>
    var start = 0
    return (0 until count).map { index ->
        val end = start + size + if (index < larger) 1 else 0
        val batch = actions.subList(start, end)
        start = end
        val ids = batch.mapNotNull { (it as? Map<*, *>)?.get("id") }.toSet()
        // mapKeys keeps the context's key order; replacing a key keeps its place.
        val batchContext = context.mapKeys { (key, _) -> key as String } +
            listOfNotNull(
                "actions" to batch,
                gaps?.let { "gaps" to it.filter { gap -> (gap as? Map<*, *>)?.get("controlId") in ids } },
            )
        body + ("context" to batchContext)
    }
}

/**
 * The checked drafts of one request's batches, in batch order, as one draft: the items in that order, the ranks of a
 * [ranked] task offset by the items of the batches before (batch 1 gets 1..k, batch 2 k+1..), the texts one after the
 * other, every source once, and the latest generation time. A single draft is returned as is.
 *
 * The AI ranks within each batch only; the order across batches is the input order (level, then catalogue). For a ranked
 * task the joined `text` numbers each batch from 1 again, so `items` (with the offset ranks) are the authoritative
 * order, not the text.
 */
internal fun merged(drafts: List<AiDraft>, ranked: Boolean): AiDraft {
    require(drafts.isNotEmpty()) { "no drafts to merge" }
    if (drafts.size == 1) return drafts.single()
    var offset = 0
    val items = drafts.flatMap { draft ->
        val shifted = draft.items.map { item -> if (ranked && item.rank != null) item.copy(rank = item.rank + offset) else item }
        offset += draft.items.size
        shifted
    }
    return drafts.first().copy(
        text = drafts.joinToString("\n\n") { it.text },
        sources = drafts.flatMap { it.sources }.distinct(),
        generatedAt = drafts.maxOf { it.generatedAt },
        aiGenerated = true,
        requiresHumanReview = true,
        items = items,
        organizationSources = drafts.flatMap { it.organizationSources }.distinct(),
    )
}
