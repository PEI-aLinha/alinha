package pt.alinha.core.jobs

import pt.alinha.pluginapi.DomainEvent
import pt.alinha.pluginapi.TenantId
import java.util.UUID
import java.time.Instant

/**
 * Why a job did not complete. [PUBLISH_FAILED], [RESULT_NOT_APPLIED], [RESULT_TOO_LARGE] and [TIMEOUT] come from the
 * core; any other code comes from the worker, and its [message] is untrusted text: show it, never act on it.
 */
data class JobError(val code: String, val message: String) {
    companion object {
        const val PUBLISH_FAILED = "publish_failed"
        val PUBLISH_FAILED_ERROR = JobError(PUBLISH_FAILED, "Job could not be queued for the workers")

        /** The worker answered, but the core could not store its result (it was dead-lettered). */
        const val RESULT_NOT_APPLIED = "result_not_applied"
        val RESULT_NOT_APPLIED_ERROR = JobError(RESULT_NOT_APPLIED, "The worker's result could not be stored")

        /** The worker answered, but its `result` was over `alinha.jobs.results.max-result-bytes` and was dropped. */
        const val RESULT_TOO_LARGE = "result_too_large"
        val RESULT_TOO_LARGE_ERROR = JobError(RESULT_TOO_LARGE, "The worker's result was too large to store")

        /** No result came back in time on the last attempt (worker died, or its result was lost): see the watchdog. */
        const val TIMEOUT = "timeout"
        val TIMEOUT_ERROR = JobError(TIMEOUT, "The worker did not answer in time")
    }
}

/**
 * The worker finished the job. The result is not in the event (it can be large): read it with
 * [JobResults.find] inside `runAs(tenantId)`. Filter by [requestedBy]/[type]; listener recipe in docs/jobs.md.
 */
data class JobCompleted(
    override val tenantId: TenantId,
    override val correlationId: UUID,
    override val occurredAt: Instant,
    val jobId: UUID,
    val type: String,
    val requestedBy: String,
    val attempt: Int,
) : DomainEvent

/** The job will not run again. Filter by [requestedBy]/[type]; listener recipe in docs/jobs.md. */
data class JobFailed(
    override val tenantId: TenantId,
    override val correlationId: UUID,
    override val occurredAt: Instant,
    val jobId: UUID,
    val type: String,
    val requestedBy: String,
    val attempt: Int,
    val error: JobError,
) : DomainEvent
