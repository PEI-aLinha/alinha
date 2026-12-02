package pt.alinha.core.access.internal

/** Permissions the core itself owns, on top of what the plugin manifests declare. */
object CorePermissions {
    /** Granted to every known role. */
    val EVERY_ROLE: Set<String> = setOf("plugins:read", "session:read")

    // Analysts follow least privilege (docs/rbac.md) and so are left out of the audit history. The legal assistant is
    // the exception: the analyst answers the questionnaire, so asking what a control means is the point (FR21).
    val BY_ROLE: Map<String, Set<String>> = mapOf(
        "consultant" to setOf("audit:read", "assistant:ask"),
        "responsible" to setOf("audit:read", "assistant:ask"),
        "analyst" to setOf("assistant:ask"),
    )

    val ALL: Set<String> = EVERY_ROLE + BY_ROLE.values.flatten()
}
