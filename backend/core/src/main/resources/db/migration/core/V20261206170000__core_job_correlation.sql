-- The correlation id of the request that dispatched the job (alinha#121), so JobCompleted / JobFailed continue the
-- same chain. Null for jobs dispatched before this column existed: they get a new id when their event is published.
alter table core.job_outbox add column correlation_id uuid;
