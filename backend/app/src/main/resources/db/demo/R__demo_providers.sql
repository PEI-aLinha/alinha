-- What the two providers collected for the demo organizations: Componentes Águeda has the code repository and the
-- external surface connected, Metalúrgica de Aveiro the external surface only. Loaded only with the `demo` profile;
-- same RNF04 exception as R__demo_organization_profiles.sql. Made-up accounts and results.
--
-- Two runs each: the older one is what the validated assessment of Águeda was evaluated with, the newer one changed
-- some results since (its "Estado atual"). The assessment's own copy of this evidence, and everything derived from it,
-- is in R__demo_assessment_story.sql: seeded rows publish no events.
--
-- No collection schedule rows, so nothing is ever collected for these organizations unless someone asks for it, and no
-- token is stored for the repository connection.
insert into coderepository.connection (
    id, tenant_id, host, auth, account, repositories, status, last_job_id, collected_job_id, last_collected_at,
    connected_at
) values (
    'de350000-0000-4000-8000-000000000001', '11111111-1111-4111-8111-111111111111', 'github', 'token',
    'compagueda-demo', array['compagueda-demo/portal-clientes', 'compagueda-demo/gestao-producao'], 'ACTIVE',
    md5('code-job-2')::uuid, md5('code-job-2')::uuid, now() - interval '2 days', now() - interval '50 days'
)
on conflict do nothing;

-- Run 1 (46 days ago): everything passes. Run 2 (2 days ago): the production repository lost its branch protection and
-- has vulnerable dependencies.
insert into coderepository.evidence (
    id, tenant_id, connection_id, job_id, repository, check_name, outcome, control_ids, strength, mapping_version,
    collected_at
)
select md5('code-' || r.run || repo.name || c.check_name)::uuid, '11111111-1111-4111-8111-111111111111',
       'de350000-0000-4000-8000-000000000001', md5('code-job-' || r.run)::uuid, repo.name, c.check_name,
       case when r.run = 2 and repo.name = 'compagueda-demo/gestao-producao'
                 and c.check_name in ('branch_protection', 'dependency_alerts')
            then 'FAIL' else 'PASS' end,
       c.control_ids, 'TECHNICALLY_VERIFIED', 1, now() - r.ago
from (values (1, interval '46 days'), (2, interval '2 days')) as r (run, ago)
cross join (values ('compagueda-demo/portal-clientes'), ('compagueda-demo/gestao-producao')) as repo (name)
cross join (values
    -- The mapping of frameworks/nis2-qnrcs/evidence-v1.yaml, version 1.
    ('branch_protection', array['PR.SP-4-S', 'ID.GA-9-E']),
    ('required_reviews', array['PR.SP-4-S', 'PR.SP-4-E']),
    ('dependency_alerts', array['ID.AR-1-B', 'ID.AR-7-B', 'ID.AR-7-E']),
    ('secret_scanning', array['PR.SP-4-S', 'PR.SP-4-E'])
) as c (check_name, control_ids)
on conflict do nothing;

insert into externalsurface.surface (
    id, tenant_id, active, activated_at, status, last_job_id, collected_job_id, last_collected_at,
    collecting_domain, authorized_domain
) values
    ('de360000-0000-4000-8000-000000000001', '11111111-1111-4111-8111-111111111111', true,
     now() - interval '50 days', 'ACTIVE', md5('surface-1-job-2')::uuid, md5('surface-1-job-2')::uuid,
     now() - interval '1 day', 'compagueda.example', 'compagueda.example'),
    ('de360000-0000-4000-8000-000000000002', '22222222-2222-4222-8222-222222222222', true,
     now() - interval '15 days', 'ACTIVE', md5('surface-2-job-1')::uuid, md5('surface-2-job-1')::uuid,
     now() - interval '5 days', 'metalaveiro.example', 'metalaveiro.example')
on conflict do nothing;

-- Web checks on the domain and www, email checks on the domain. caa is a recommendation: it maps to no control.
-- Águeda, 46 days ago: no redirect to https, no HSTS, no CSP, DMARC not enforced, no security.txt. Yesterday the
-- redirect and HSTS were fixed. Metalúrgica, 5 days ago: DMARC and MTA-STS fail.
insert into externalsurface.evidence (
    id, tenant_id, surface_id, job_id, domain, host, check_name, outcome, control_ids, strength, mapping_version,
    collected_at
)
select md5('surface-' || r.surface || '-' || r.run || h.host || c.check_name)::uuid, r.tenant_id::uuid,
       r.surface_id::uuid, md5('surface-' || r.surface || '-job-' || r.run)::uuid, r.domain, h.host, c.check_name,
       case when c.check_name = any (r.failing) then 'FAIL' else 'PASS' end,
       c.control_ids, 'TECHNICALLY_VERIFIED', 1, now() - r.ago
from (values
    (1, 1, '11111111-1111-4111-8111-111111111111', 'de360000-0000-4000-8000-000000000001', 'compagueda.example',
     interval '46 days', array['https_redirect', 'hsts', 'csp', 'dmarc', 'security_txt']),
    (1, 2, '11111111-1111-4111-8111-111111111111', 'de360000-0000-4000-8000-000000000001', 'compagueda.example',
     interval '1 day', array['csp', 'dmarc', 'security_txt']),
    (2, 1, '22222222-2222-4222-8222-222222222222', 'de360000-0000-4000-8000-000000000002', 'metalaveiro.example',
     interval '5 days', array['dmarc', 'mta_sts'])
) as r (surface, run, tenant_id, surface_id, domain, ago, failing)
cross join lateral (values (r.domain), ('www.' || r.domain)) as h (host)
cross join (values
    -- external-surface's ControlMapping, version 1. true: checked once, on the domain itself.
    ('tls_version', false, array['PR.SD-2-B']),
    ('tls_certificate', false, array['PR.SD-2-B']),
    ('https_redirect', false, array['PR.SD-2-B']),
    ('tls_legacy', false, array['PR.SD-2-B', 'PR.SP-1-B']),
    ('hsts', false, array['PR.SD-2-B', 'PR.SP-1-B']),
    ('csp', false, array['PR.SP-1-B']),
    ('security_txt', false, array['ID.AR-7-S']),
    ('spf', true, array['PR.SP-1-B']),
    ('dmarc', true, array['PR.SP-1-B']),
    ('mta_sts', true, array['PR.SD-2-E']),
    ('caa', true, array[]::text[])
) as c (check_name, domain_only, control_ids)
where not c.domain_only or h.host = r.domain
on conflict do nothing;
