package pt.alinha.core.aigateway

import java.time.Instant
import java.util.UUID

/**
 * The conversation of the current organization (the token's tenant) that is waiting for the consultant, if any: ids and
 * reason only, never any text (like the handoff inbox, ADR 0018). Read-only and audit-free.
 *
 * For a plugin backend that wants to show it next to its own data (e.g. the plan validation): inject it with
 * `ObjectProvider<ActiveHandoffLookup>` and keep working when it is absent (ADR 0012). The frontend normally calls
 * `GET /api/assistant/conversations/active-handoff` instead.
 */
interface ActiveHandoffLookup {
    /** The most recently handed-off conversation of the current organization that is still active, or `null`. */
    fun current(): ActiveHandoff?
}

/** [reason] is the wire name of [HandoffReason]: `requested`, `low_confidence` or `out_of_scope`. */
data class ActiveHandoff(val conversationId: UUID, val reason: String, val handedOffAt: Instant)
