-- Critical services, assets and risks of the two demo organizations with an assessment. Loaded only with the `demo`
-- profile; same RNF04 exception as R__demo_organization_profiles.sql. Made-up data; owners are roles, not people.
-- Runs after R__demo_assessment_story.sql, whose roadmap actions the risks link to.
insert into riskassets.critical_service (
    id, tenant_id, version, name, description, owner, criticality, created_at, updated_at
)
select s.id::uuid, s.tenant::uuid, 0, s.name, s.description, s.owner, s.criticality, now() - s.ago, now() - s.ago
from (values
    ('de370000-0000-4000-8000-000000000001', '11111111-1111-4111-8111-111111111111', 'Linha de produção',
     'Maquinação e montagem dos componentes entregues à indústria automóvel.', 'Direção de produção', 'HIGH', interval '60 days'),
    ('de370000-0000-4000-8000-000000000002', '11111111-1111-4111-8111-111111111111', 'Encomendas e faturação',
     'Receção de encomendas dos clientes e emissão de faturas.', 'Direção financeira', 'HIGH', interval '60 days'),
    ('de370000-0000-4000-8000-000000000003', '11111111-1111-4111-8111-111111111111', 'Correio e partilha de ficheiros',
     'Email da empresa e documentos partilhados.', 'Equipa técnica', 'MEDIUM', interval '58 days'),
    ('de370000-0000-4000-8000-000000000004', '22222222-2222-4222-8222-222222222222', 'Projeto e orçamentação',
     'Desenhos técnicos e propostas aos clientes.', 'Direção técnica', 'HIGH', interval '18 days')
) as s (id, tenant, name, description, owner, criticality, ago)
on conflict do nothing;

insert into riskassets.asset (
    id, tenant_id, version, name, description, owner, criticality, type, created_at, updated_at
)
select a.id::uuid, a.tenant::uuid, 0, a.name, a.description, a.owner, a.criticality, a.type,
       now() - a.ago, now() - a.ago
from (values
    ('de380000-0000-4000-8000-000000000001', '11111111-1111-4111-8111-111111111111', 'Servidor de produção',
     'Programas das máquinas e registo de produção.', 'Equipa técnica', 'HIGH', 'SERVER', interval '60 days'),
    ('de380000-0000-4000-8000-000000000002', '11111111-1111-4111-8111-111111111111', 'Sistema de gestão (ERP)',
     'Encomendas, existências e faturação.', 'Direção financeira', 'HIGH', 'APPLICATION', interval '60 days'),
    ('de380000-0000-4000-8000-000000000003', '11111111-1111-4111-8111-111111111111', 'Portal de clientes',
     'Aplicação web onde os clientes acompanham as encomendas.', 'Equipa técnica', 'MEDIUM', 'APPLICATION', interval '59 days'),
    ('de380000-0000-4000-8000-000000000004', '11111111-1111-4111-8111-111111111111', 'Cópias de segurança',
     'Disco de rede no mesmo edifício dos servidores.', 'Equipa técnica', 'HIGH', 'STORAGE', interval '59 days'),
    ('de380000-0000-4000-8000-000000000005', '11111111-1111-4111-8111-111111111111', 'Rede da fábrica',
     'Rede que liga os escritórios e as máquinas.', 'Equipa técnica', 'HIGH', 'NETWORK', interval '58 days'),
    ('de380000-0000-4000-8000-000000000006', '11111111-1111-4111-8111-111111111111', 'Correio eletrónico',
     'Serviço de email na nuvem.', 'Equipa técnica', 'MEDIUM', 'CLOUD_SERVICE', interval '58 days'),
    ('de380000-0000-4000-8000-000000000007', '22222222-2222-4222-8222-222222222222', 'Servidor de ficheiros',
     'Desenhos e propostas.', 'Direção técnica', 'HIGH', 'SERVER', interval '18 days'),
    ('de380000-0000-4000-8000-000000000008', '22222222-2222-4222-8222-222222222222', 'Programa de desenho (CAD)',
     'Postos de trabalho do gabinete técnico.', 'Direção técnica', 'MEDIUM', 'APPLICATION', interval '18 days')
) as a (id, tenant, name, description, owner, criticality, type, ago)
on conflict do nothing;

insert into riskassets.service_asset (tenant_id, service_id, asset_id)
select a.tenant_id, l.service::uuid, a.id
from (values
    ('de370000-0000-4000-8000-000000000001', 'de380000-0000-4000-8000-000000000001'),
    ('de370000-0000-4000-8000-000000000001', 'de380000-0000-4000-8000-000000000005'),
    ('de370000-0000-4000-8000-000000000002', 'de380000-0000-4000-8000-000000000002'),
    ('de370000-0000-4000-8000-000000000002', 'de380000-0000-4000-8000-000000000003'),
    ('de370000-0000-4000-8000-000000000003', 'de380000-0000-4000-8000-000000000006'),
    ('de370000-0000-4000-8000-000000000004', 'de380000-0000-4000-8000-000000000007'),
    ('de370000-0000-4000-8000-000000000004', 'de380000-0000-4000-8000-000000000008')
) as l (service, asset)
join riskassets.asset a on a.id = l.asset::uuid
on conflict do nothing;

insert into riskassets.risk (
    id, tenant_id, version, asset_id, threat, vulnerability, likelihood, impact, score, treatment, status,
    acceptance_justification, plain_language, created_at, updated_at
)
select r.id::uuid, r.tenant::uuid, 0, r.asset::uuid, r.threat, r.vulnerability, r.likelihood, r.impact,
       r.likelihood * r.impact, r.treatment, r.status, r.justification, r.plain, now() - r.ago, now() - r.ago
from (values
    ('de390000-0000-4000-8000-000000000001', '11111111-1111-4111-8111-111111111111',
     'de380000-0000-4000-8000-000000000001', 'Ataque de ransomware que cifra os servidores',
     'Cópias de segurança na mesma rede', 4, 5, 'MITIGATE', 'IN_TREATMENT', null,
     'A produção pode parar durante dias se um programa malicioso bloquear os servidores.', interval '40 days'),
    ('de390000-0000-4000-8000-000000000002', '11111111-1111-4111-8111-111111111111',
     'de380000-0000-4000-8000-000000000006', 'Emails falsos em nome da empresa',
     'DMARC não está a recusar mensagens falsificadas', 4, 3, 'MITIGATE', 'IN_TREATMENT', null,
     'Alguém pode enviar emails que parecem da empresa a clientes e fornecedores.', interval '40 days'),
    ('de390000-0000-4000-8000-000000000003', '11111111-1111-4111-8111-111111111111',
     'de380000-0000-4000-8000-000000000003', 'Acesso indevido através de uma biblioteca vulnerável',
     'Dependências desatualizadas', 3, 4, 'MITIGATE', 'OPEN', null,
     'Uma falha conhecida no portal pode expor dados dos clientes.', interval '38 days'),
    ('de390000-0000-4000-8000-000000000004', '11111111-1111-4111-8111-111111111111',
     'de380000-0000-4000-8000-000000000005', 'Falha de energia prolongada', null, 2, 3, 'ACCEPT', 'ACCEPTED',
     'O gerador cobre os equipamentos essenciais.', 'Um corte de energia longo pode atrasar entregas.', interval '38 days'),
    ('de390000-0000-4000-8000-000000000005', '22222222-2222-4222-8222-222222222222',
     'de380000-0000-4000-8000-000000000007', 'Perda dos desenhos técnicos', 'Sem teste de recuperação', 3, 5,
     'MITIGATE', 'OPEN', null, 'Perder os desenhos obriga a refazer propostas e peças.', interval '17 days'),
    ('de390000-0000-4000-8000-000000000006', '22222222-2222-4222-8222-222222222222',
     'de380000-0000-4000-8000-000000000008', 'Palavras-passe partilhadas entre postos de trabalho', null, 3, 3,
     null, 'OPEN', null, 'Não se sabe quem fez cada alteração.', interval '17 days')
) as r (id, tenant, asset, threat, vulnerability, likelihood, impact, treatment, status, justification, plain, ago)
on conflict do nothing;

-- The company's own estimates of the financial exposure, in euros (three of the six risks have one).
update riskassets.risk r
set exposure_min_eur = e.min_eur, exposure_max_eur = e.max_eur
from (values
    ('de390000-0000-4000-8000-000000000001', 20000, 80000),
    ('de390000-0000-4000-8000-000000000003', 5000, 25000),
    ('de390000-0000-4000-8000-000000000005', 10000, 40000)
) as e (id, min_eur, max_eur)
where r.id = e.id::uuid and r.exposure_min_eur is null;

-- The risks each roadmap action of Águeda's validated plan helps with (the register ranks the plan by them).
insert into riskassets.risk_action (risk_id, action_id, control_id)
select r.id, a.id, a.control_id
from (values
    ('de390000-0000-4000-8000-000000000001', 'PR.SD-5-B'),
    ('de390000-0000-4000-8000-000000000001', 'ID.GA-1-B'),
    ('de390000-0000-4000-8000-000000000002', 'PR.SP-1-B'),
    ('de390000-0000-4000-8000-000000000003', 'ID.AR-1-B'),
    ('de390000-0000-4000-8000-000000000003', 'ID.AR-7-S')
) as l (risk, control)
join riskassets.risk r on r.id = l.risk::uuid
join assessment.roadmap_action a on a.control_id = l.control and a.tenant_id = r.tenant_id
join assessment.roadmap m on m.id = a.roadmap_id and m.assessment_id = 'de330000-0000-4000-8000-000000000002'
on conflict do nothing;

-- dashboard-reports counts risks from RiskRegistered events, which seeded rows do not publish.
insert into dashboardreports.risk_entry (id, tenant_id, risk_id)
select md5('risk-entry-' || id)::uuid, tenant_id, id from riskassets.risk where id::text like 'de390000-%'
on conflict do nothing;

-- Proposals from the integrations (alinha#17): pending, so the consultant sees how a suggestion looks.
insert into riskassets.integration_suggestion (
    id, tenant_id, version, kind, status, dedupe_key, asset_key, source_provider, source_evidence_id, title, detail,
    asset_type, threat, vulnerability, likelihood, impact, created_at
)
values
    ('de3a0000-0000-4000-8000-000000000001', '11111111-1111-4111-8111-111111111111', 0, 'ASSET', 'PROPOSED',
     'asset:code-repository:demo/portal', null, 'code-repository', 'de3a0000-0000-4000-8000-0000000000e1',
     'Repositório demo/portal', 'Repositório de código ligado à plataforma.', 'APPLICATION',
     null, null, null, null, now() - interval '1 day'),
    ('de3a0000-0000-4000-8000-000000000002', '11111111-1111-4111-8111-111111111111', 0, 'RISK', 'PROPOSED',
     'risk:code-repository:demo/portal:required_reviews', 'asset:code-repository:demo/portal', 'code-repository',
     'de3a0000-0000-4000-8000-0000000000e2', 'Repositório demo/portal: alterações sem aprovação de outra pessoa', null, null,
     'Uma segunda pessoa a rever apanha erros e falhas de segurança antes de chegarem ao produto.',
     'Os pedidos de integração podem ser aceites sem a aprovação de outra pessoa.', 3, 3, now() - interval '1 day'),
    -- From the organization's profile (sector, size): no evidence behind it.
    ('de3a0000-0000-4000-8000-000000000003', '11111111-1111-4111-8111-111111111111', 0, 'ASSET', 'PROPOSED',
     'asset:profile:backups', null, 'organization', null, 'Cópias de segurança',
     'Sugestão geral para a sua organização. As cópias dos ficheiros e dos dados de que a organização precisa para voltar a trabalhar.',
     'STORAGE', null, null, null, null, now() - interval '12 hours'),
    ('de3a0000-0000-4000-8000-000000000004', '11111111-1111-4111-8111-111111111111', 0, 'RISK', 'PROPOSED',
     'risk:profile:backups', 'asset:profile:backups', 'organization', null, 'Cópias de segurança: risco habitual', null, null,
     'Um ataque de ransomware cifra os dados e as cópias, e a organização fica parada.',
     'As cópias estão ligadas à rede principal e nunca se testou recuperá-las.', 2, 3, now() - interval '12 hours')
on conflict do nothing;
