package pt.alinha.core.audit.internal

import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Sort
import org.springframework.format.annotation.DateTimeFormat
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import pt.alinha.core.access.RequiresPermission
import pt.alinha.core.access.internal.RolePermissionRegistry
import pt.alinha.core.audit.AuditEntry
import pt.alinha.core.audit.AuditFilter
import pt.alinha.core.audit.AuditHistory
import java.time.Instant

/** Same shape as every paginated response in the contract (`PageMeta` + `items`). */
data class AuditPage(val items: List<AuditEntry>, val page: Int, val pageSize: Int, val total: Long)

/**
 * `audit:read` reads the history of one record whose id the caller knows (`entityType` + `entityId`): that is all
 * the client's Designated Officer gets. Listing the whole trail, or every record of a type, needs `audit:read-all`
 * (consultant only). Whether the caller may see that record is **not** checked (#222, known gap in `docs/audit.md`).
 *
 * The permission check runs first, so without `audit:read-all` a request missing either parameter is a 403 even if
 * its dates are also invalid.
 */
@RestController
class AuditHistoryController(
    private val history: AuditHistory,
    private val permissions: RolePermissionRegistry,
) {

    @RequiresPermission("audit", "read")
    @GetMapping("/api/audit/events")
    fun list(
        @RequestParam(required = false) entityType: String?,
        @RequestParam(required = false) entityId: String?,
        @RequestParam(required = false) actor: String?,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) from: Instant?,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) to: Instant?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "20") pageSize: Int,
    ): AuditPage {
        if (!hasBothRecordParams(entityType, entityId) && READ_ALL !in permissions.permissionsOfCurrentUser()) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Só pode consultar o histórico de um registo de cada vez.")
        }
        if (from != null && to != null && from.isAfter(to)) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "A data inicial não pode ser posterior à data final.")
        }
        val pageable = PageRequest.of(
            page.coerceAtLeast(0),
            pageSize.coerceIn(1, MAX_PAGE_SIZE),
            // id breaks ties (same transaction or millisecond) so offset pages never skip or repeat rows.
            Sort.by(Sort.Direction.DESC, "occurredAt").and(Sort.by(Sort.Direction.DESC, "id")),
        )
        val result = history.find(AuditFilter(entityType, entityId, actor, from, to), pageable)
        return AuditPage(result.content, result.number, result.size, result.totalElements)
    }

    private fun hasBothRecordParams(entityType: String?, entityId: String?): Boolean =
        !entityType.isNullOrBlank() && !entityId.isNullOrBlank()

    private companion object {
        const val MAX_PAGE_SIZE = 100
        const val READ_ALL = "audit:read-all"
    }
}
