-- Finished AI requests are deleted after `alinha.ai.retention` (180 days by default, RNF15, #318): their drafts are text
-- built from client data. Open requests are never deleted. The Audit Trail keeps every draft's provenance.
grant delete on core.ai_request to alinha_app;

-- The daily clean-up looks for finished requests by age.
create index ai_request_finished_idx on core.ai_request (finished_at) where status in ('completed', 'failed');
