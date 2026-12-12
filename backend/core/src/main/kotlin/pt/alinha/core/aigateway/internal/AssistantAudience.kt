package pt.alinha.core.aigateway.internal

import pt.alinha.core.access.Permissions

/**
 * Who the assistant is talking to, as `context.assistant.role` and `context.assistant.area` of the AI contract: the
 * voice it uses and what it may say it can do. Derived here from the caller's permissions, which come from the
 * token (docs/rbac.md), never from the question or any field the client sends.
 *
 * Only core permissions are read, so the core names no plugin: the consultant is the only role with
 * `conversation:review`, and the analyst is the only organization role without `audit:read` (least privilege, the
 * Designated Officer has it). A caller the rule cannot place gets the narrowest voice, [TECHNICAL].
 */
internal object AssistantAudience {
    const val CLIENT = "client"
    const val TECHNICAL = "technical"
    const val CONSULTANT = "consultant"
    const val AREA_CLIENT = "client"
    const val AREA_PORTFOLIO = "portfolio"

    fun roleOf(permissions: Permissions): String = when {
        permissions.has("conversation", "review") -> CONSULTANT
        permissions.has("audit", "read") -> CLIENT
        else -> TECHNICAL
    }

    /** The consultant works in the portfolio area (`/portfolio/...`), every other role in the client's (`/org/...`), as the roles open them. */
    fun areaOf(role: String): String = if (role == CONSULTANT) AREA_PORTFOLIO else AREA_CLIENT

    fun of(permissions: Permissions): Map<String, String> {
        val role = roleOf(permissions)
        return mapOf("role" to role, "area" to areaOf(role))
    }
}
