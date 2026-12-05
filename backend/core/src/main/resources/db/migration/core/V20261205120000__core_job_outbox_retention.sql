-- Retention of finished jobs (#87): the application role may delete them, and the purge finds them by date.
-- Only rows that have ended (completed, failed, or dead with its JobFailed emitted) are ever deleted; the audit
-- trail keeps the history.
grant delete on core.job_outbox to alinha_app;

create index job_outbox_finished_idx on core.job_outbox (finished_at)
    where status in ('completed', 'failed', 'dead') and finished_at is not null;
