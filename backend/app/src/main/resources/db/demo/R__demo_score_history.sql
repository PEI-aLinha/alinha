-- The score history of Componentes Águeda for the demo (dashboard-reports#12): eight weekly points that rise, dip once
-- when a check started failing, and recover. The last point is today's, copied from the validated assessment's own
-- coverage (R__demo_assessment_story.sql), so the trend and the dashboard never disagree. Loaded only with the `demo`
-- profile; same RNF04 exception as the other R__demo_ files. Made-up figures.
insert into dashboardreports.score_snapshot (id, tenant_id, framework, snapshot_date, coverage, open_gaps, assessment_id, version)
select md5('demo-score-' || p.days_ago)::uuid, a.tenant_id, a.framework, current_date - p.days_ago,
       case when p.days_ago = 0 then a.coverage else p.coverage end,
       case when p.days_ago = 0 then a.open_gaps else p.open_gaps end,
       a.assessment_id, 0
from (values
    (49, 0.18, 78), (42, 0.22, 76), (35, 0.25, 75), (28, 0.27, 74),
    (21, 0.24, 77), (14, 0.27, 74), (7, 0.28, 73), (0, 0.0, 0)
) as p (days_ago, coverage, open_gaps)
join dashboardreports.assessment_summary a
  on a.tenant_id = '11111111-1111-4111-8111-111111111111' and a.framework = 'nis2-qnrcs'
 and a.validated_at is not null and a.coverage is not null and a.open_gaps is not null
on conflict do nothing;
