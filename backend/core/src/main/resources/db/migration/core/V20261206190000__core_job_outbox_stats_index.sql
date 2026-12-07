-- Job queue metrics and the jobsOutbox health check (alinha#87): JobOutboxRepository.queueStats() reads only the
-- statuses it counts, so finished rows (kept for retention.finished-after, 90 days by default) are never scanned.
-- publish_failures is included so the aggregate can be answered from the index alone.
create index job_outbox_stats_idx on core.job_outbox (status, created_at) include (publish_failures)
    where status in ('pending', 'published', 'dead');
