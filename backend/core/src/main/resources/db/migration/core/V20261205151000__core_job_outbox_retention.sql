-- Retention (alinha#87): the job retention deletes finished rows, so the runtime role needs DELETE on the outbox.
grant delete on core.job_outbox to alinha_app;
