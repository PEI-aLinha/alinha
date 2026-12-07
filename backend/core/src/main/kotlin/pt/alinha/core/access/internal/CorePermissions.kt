package pt.alinha.core.access.internal

/** Permissions the core itself owns, on top of what the plugin manifests declare. */
object CorePermissions {
    private val CONVERSATION = arrayOf("conversation:read", "conversation:write")

    /** Granted to every known role. */
    val EVERY_ROLE: Set<String> = setOf("plugins:read", "session:read")

    // audit:read: analysts excluded, least privilege, same rule as results/roadmap (docs/rbac.md). It reads the
    // history of one record (entityType + entityId).
    // audit:read-all: the whole trail of an organization, for the consultant's Histórico page only (US09, #222).
    // user:read: people's names (POST /api/users/names) for every role of an organization, not a registrant (#204).
    // conversation:read/write: the AI assistant's conversations, each person only their own; conversation:review: the
    // consultant approves the replies held for review (#350, ADR 0016).
    val BY_ROLE: Map<String, Set<String>> = mapOf(
        "consultant" to setOf("audit:read", "audit:read-all", "user:read", "assistant:ask", *CONVERSATION, "conversation:review"),
        "responsible" to setOf("audit:read", "user:read", "assistant:ask", *CONVERSATION),
        "analyst" to setOf("user:read", "assistant:ask", *CONVERSATION),
    )

    val ALL: Set<String> = EVERY_ROLE + BY_ROLE.values.flatten()
}
