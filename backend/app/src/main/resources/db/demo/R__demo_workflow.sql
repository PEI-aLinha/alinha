-- The demo's working day (close-the-loop): what the analyst, the Designated Officer and the consultant find waiting
-- for them. Loaded only with the `demo` profile; same RNF04 exception as R__demo_organization_profiles.sql (fixture
-- data, no actor, so no audit history). Runs after the other db/demo files (Flyway orders repeatable scripts by
-- description), because it builds on their assessments, roadmap actions, risks and control states.
--
-- Everything is relative to the day the seed runs (`current_date`), so the calendar always has overdue work, work
-- this week and work next month. Every statement is skipped on a second run: ON CONFLICT on the seed's own ids, or a
-- guard on the column it fills in, so nothing an operator changed afterwards is overwritten.
--
-- Persons are the demo accounts of deploy/keycloak/alinha-realm.json (`sub` only, RNF15):
--   5eed...0001 Rui Santos (responsible)  5eed...0002 Pedro Almeida (analyst)  5eed...0003 Marta Ferreira (consultant)

-- 1. Risks being mitigated now say what it should cost and by when. Only a MITIGATE risk with at least one linked
--    roadmap action has them (the three of Componentes Águeda that R__demo_risk_assets.sql links to the plan).
update riskassets.risk r
set mitigation_cost_eur = m.cost_eur, mitigation_due_on = current_date + m.days
from (values
    ('de390000-0000-4000-8000-000000000001', 18000, 45),
    ('de390000-0000-4000-8000-000000000002', 2500, 20),
    ('de390000-0000-4000-8000-000000000003', 6000, 33)
) as m (id, cost_eur, days)
where r.id = m.id::uuid and r.treatment = 'MITIGATE' and r.mitigation_cost_eur is null
  and exists (select 1 from riskassets.risk_action ra where ra.risk_id = r.id);

-- 2. Two suppliers in the asset register: one whose review is late ("Revisão atrasada"), one not due for a while.
insert into riskassets.asset (
    id, tenant_id, version, name, description, owner, criticality, type, next_review_on, created_at, updated_at
)
select v.id::uuid, v.tenant::uuid, 0, v.name, v.description, v.owner, v.criticality, 'VENDOR',
       current_date + v.review_days, now() - interval '30 days', now() - interval '30 days'
from (values
    ('de380000-0000-4000-8000-000000000009', '11111111-1111-4111-8111-111111111111', 'Gestão Total Software, Lda.',
     'Fornecedor do sistema de gestão (ERP) e do suporte técnico.', 'Direção financeira', 'HIGH', -21),
    ('de380000-0000-4000-8000-000000000010', '11111111-1111-4111-8111-111111111111', 'Manutenção Industrial do Vouga, Lda.',
     'Assistência remota às máquinas da linha de produção.', 'Direção de produção', 'MEDIUM', 75)
) as v (id, tenant, name, description, owner, criticality, review_days)
on conflict do nothing;

-- 3. Work given to Pedro (analyst) and Rui (responsible): overdue, this week and next month, for the calendar.
--    Each one is a roadmap action of the validated plan, so the task and the plan agree: the action gets the same
--    assignee and the date the organization chose (client_due_on).
update assessment.roadmap_action a
set assignee_id = w.assignee, client_due_on = current_date + w.days
from (values
    ('ID.AR-1-B', '5eed0000-0000-4000-8000-000000000002', 3),
    ('PR.GA-1-B', '5eed0000-0000-4000-8000-000000000002', 19),
    ('PR.SD-5-B', '5eed0000-0000-4000-8000-000000000002', 33),
    ('PR.GA-5-B', '5eed0000-0000-4000-8000-000000000001', 2),
    ('PR.RI-1-B', '5eed0000-0000-4000-8000-000000000001', 28),
    ('DE.MC-4-B', '5eed0000-0000-4000-8000-000000000001', 45)
) as w (control, assignee, days)
join assessment.roadmap rm on rm.assessment_id = 'de330000-0000-4000-8000-000000000002'
where a.roadmap_id = rm.id and a.control_id = w.control and a.assignee_id is null;

insert into organization.task (
    id, tenant_id, version, type, type_label, reference, title, link, assignee, due_date, status, assigned_at
)
select w.id::uuid, a.tenant_id, 0, 'assessment-roadmap-action', 'Ação do plano', a.id::text, a.title,
       'assessment/roadmap', w.assignee, current_date + w.days, 'OPEN', now() - interval '2 days'
from (values
    ('de3b0000-0000-4000-8000-000000000401', 'ID.AR-1-B', '5eed0000-0000-4000-8000-000000000002', 3),
    ('de3b0000-0000-4000-8000-000000000402', 'PR.GA-1-B', '5eed0000-0000-4000-8000-000000000002', 19),
    ('de3b0000-0000-4000-8000-000000000403', 'PR.SD-5-B', '5eed0000-0000-4000-8000-000000000002', 33),
    ('de3b0000-0000-4000-8000-000000000404', 'PR.GA-5-B', '5eed0000-0000-4000-8000-000000000001', 2),
    ('de3b0000-0000-4000-8000-000000000405', 'PR.RI-1-B', '5eed0000-0000-4000-8000-000000000001', 28),
    ('de3b0000-0000-4000-8000-000000000406', 'DE.MC-4-B', '5eed0000-0000-4000-8000-000000000001', 45)
) as w (id, control, assignee, days)
join assessment.roadmap rm on rm.assessment_id = 'de330000-0000-4000-8000-000000000002'
join assessment.roadmap_action a on a.roadmap_id = rm.id and a.control_id = w.control
on conflict do nothing;

-- 4. Failed checks turned into tasks. The external-surface checks of ID.AR-7-S and PR.SP-1-B fail (the control states
--    say EVIDENCE_FAILED); each one now has a task with a deadline, and the control state records that it was assigned.
insert into organization.task (
    id, tenant_id, version, type, type_label, reference, title, link, assignee, due_date, status, assigned_at
)
values
    ('de3b0000-0000-4000-8000-000000000407', '11111111-1111-4111-8111-111111111111', 0, 'assessment-control-fix',
     'Corrigir medida de segurança', 'nis2-qnrcs/PR.SP-1-B', 'Corrigir: Configuração base segura',
     'assessment/results', '5eed0000-0000-4000-8000-000000000002', current_date + 4, 'OPEN', now() - interval '1 day'),
    ('de3b0000-0000-4000-8000-000000000408', '11111111-1111-4111-8111-111111111111', 0, 'assessment-control-fix',
     'Corrigir medida de segurança', 'nis2-qnrcs/ID.AR-7-S', 'Corrigir: Processo de gestão de vulnerabilidades',
     'assessment/results', '5eed0000-0000-4000-8000-000000000001', current_date + 6, 'OPEN', now() - interval '1 day')
on conflict do nothing;

update assessment.control_state
set announced = true, task_assigned = true
where tenant_id = '11111111-1111-4111-8111-111111111111'
  and assessment_id = 'de330000-0000-4000-8000-000000000002'
  and control_id in ('PR.SP-1-B', 'ID.AR-7-S')
  and not task_assigned;

-- The task already seeded for ID.AR-7-B (a failed code-repository check) had no deadline.
update notifications.task_deadline d set due_date = current_date + 2
from organization.task t
where t.id = d.task_id and t.tenant_id = '11111111-1111-4111-8111-111111111111'
  and t.type = 'assessment-control-fix' and t.reference = 'nis2-qnrcs/ID.AR-7-B' and t.due_date is null;
update organization.task set due_date = current_date + 2
where tenant_id = '11111111-1111-4111-8111-111111111111'
  and type = 'assessment-control-fix' and reference = 'nis2-qnrcs/ID.AR-7-B' and due_date is null;

-- What the notifications plugin keeps for the deadline reminders, and the "asked of you" notice of each new task.
insert into notifications.task_deadline (task_id, tenant_id, task_type, assignee, due_date, open, changed_at)
select id, tenant_id, type, assignee, due_date, true, now()
from organization.task
where id::text like 'de3b0000-0000-4000-8000-00000000040%'
on conflict do nothing;

insert into notifications.notification (id, tenant_id, recipient, kind, title, body, link, emailed, event_key, read_at, created_at)
select md5('wf-notice-' || t.id)::uuid, t.tenant_id, t.assignee, 'task', 'Pedido a si: ' || t.title,
       t.type_label || '. Prazo: ' || to_char(t.due_date, 'DD/MM/YYYY') || '.',
       '/org/' || t.tenant_id || '/tasks', true, 'TaskAssigned:' || t.id || ':seed', null, t.assigned_at
from organization.task t
where t.id::text like 'de3b0000-0000-4000-8000-00000000040%'
on conflict do nothing;

-- 5. More submitted assessments waiting for the consultant (Metalúrgica de Aveiro already has one): Laticínios Bairrada
--    and Eletro Mondego. Each is the metalworks' assessment (same questionnaire, answers, results and plan, so the
--    stored results are exactly what the engine computes) for another organization, EVALUATED and not validated.
insert into assessment.assessment (
    id, tenant_id, framework, catalogue_version, max_level, nis2_classification, nis2_classification_official,
    rules_version, scope_input, status, created_at, updated_at
)
select c.id::uuid, c.tenant::uuid, a.framework, a.catalogue_version, a.max_level, a.nis2_classification,
       a.nis2_classification_official, a.rules_version,
       jsonb_set(jsonb_set(jsonb_set(a.scope_input, '{size,employees}', to_jsonb(c.employees)),
                           '{size,annualTurnoverEur}', to_jsonb(c.turnover)),
                 '{nis2,entityTypes}', to_jsonb(array[c.entity_type])),
       'EVALUATED', now() - c.created_ago, now() - c.submitted_ago
from (values
    ('de330000-0000-4000-8000-000000000004', '55555555-5555-4555-8555-555555555555', 140, 26000000, 'FOOD',
     interval '12 days', interval '2 days'),
    ('de330000-0000-4000-8000-000000000005', '88888888-8888-4888-8888-888888888888', 95, 14500000,
     'ELECTRICAL_EQUIPMENT_MANUFACTURING', interval '9 days', interval '1 day')
) as c (id, tenant, employees, turnover, entity_type, created_ago, submitted_ago)
cross join assessment.assessment a
where a.id = 'de330000-0000-4000-8000-000000000003'
on conflict (id) do nothing;

insert into assessment.answer (id, tenant_id, assessment_id, question_id, value, answered_at)
select gen_random_uuid(), n.tenant_id, n.id, o.question_id, o.value, n.updated_at - interval '1 day'
from assessment.assessment n
join assessment.answer o on o.assessment_id = 'de330000-0000-4000-8000-000000000003'
where n.id in ('de330000-0000-4000-8000-000000000004', 'de330000-0000-4000-8000-000000000005')
on conflict do nothing;

insert into assessment.result (id, tenant_id, assessment_id, engine_version, current_level, target_level, coverage, controls, evaluated_at, evaluation, evidence)
select md5('wf-result-' || n.id)::uuid, n.tenant_id, n.id, r.engine_version, r.current_level, r.target_level, r.coverage,
       r.controls, n.updated_at, r.evaluation, r.evidence
from assessment.assessment n
join assessment.result r on r.assessment_id = 'de330000-0000-4000-8000-000000000003'
where n.id in ('de330000-0000-4000-8000-000000000004', 'de330000-0000-4000-8000-000000000005')
on conflict do nothing;

insert into assessment.roadmap (id, tenant_id, assessment_id, rules_version, generated_at)
select md5('wf-roadmap-' || n.id)::uuid, n.tenant_id, n.id, r.rules_version, n.updated_at
from assessment.assessment n
join assessment.roadmap r on r.assessment_id = 'de330000-0000-4000-8000-000000000003'
where n.id in ('de330000-0000-4000-8000-000000000004', 'de330000-0000-4000-8000-000000000005')
on conflict do nothing;

insert into assessment.roadmap_action (id, tenant_id, roadmap_id, position, control_id, title, priority, owner, due_on, legal_references, evidence, proposed, status, assignee_id, client_due_on)
select md5('wf-action-' || n.id || a.control_id)::uuid, n.tenant_id, md5('wf-roadmap-' || n.id)::uuid, a.position,
       a.control_id, a.title, a.priority, a.owner, a.due_on, a.legal_references, a.evidence, a.proposed, 'TODO', null, null
from assessment.assessment n
join assessment.roadmap r on r.assessment_id = 'de330000-0000-4000-8000-000000000003'
join assessment.roadmap_action a on a.roadmap_id = r.id
where n.id in ('de330000-0000-4000-8000-000000000004', 'de330000-0000-4000-8000-000000000005')
on conflict do nothing;

-- What the consultant's portfolio and review queue read: the summary of each submitted assessment, who follows the
-- client, and the notice that it arrived (Marta).
insert into dashboardreports.assessment_summary (id, tenant_id, assessment_id, framework, catalogue_version, evaluated_at, validated_at, version, coverage, open_gaps, engine_version, validated_by, evaluated_controls)
select md5('wf-summary-' || n.id)::uuid, n.tenant_id, n.id, s.framework, s.catalogue_version, n.updated_at, null, 1,
       s.coverage, s.open_gaps, s.engine_version, null, s.evaluated_controls
from assessment.assessment n
join dashboardreports.assessment_summary s on s.assessment_id = 'de330000-0000-4000-8000-000000000003'
where n.id in ('de330000-0000-4000-8000-000000000004', 'de330000-0000-4000-8000-000000000005')
on conflict do nothing;

insert into dashboardreports.consultant_assignment (id, tenant_id, consultant_id, assigned_at, version)
select md5('wf-assignment-' || n.tenant_id)::uuid, n.tenant_id, '5eed0000-0000-4000-8000-000000000003',
       n.created_at, 0
from assessment.assessment n
where n.id in ('de330000-0000-4000-8000-000000000004', 'de330000-0000-4000-8000-000000000005')
on conflict do nothing;

insert into notifications.notification (id, tenant_id, recipient, kind, title, body, link, emailed, event_key, read_at, created_at)
select md5('wf-submitted-' || n.id)::uuid, n.tenant_id, '5eed0000-0000-4000-8000-000000000003', 'assessment',
       p.name || ' submeteu a avaliação',
       'Reveja os resultados, registe os riscos e valide o plano de ação.',
       '/portfolio/' || n.tenant_id, true, 'AssessmentSubmitted:' || n.id || ':seed', null, n.updated_at
from assessment.assessment n
join organization.organization_profile p on p.tenant_id = n.tenant_id
where n.id in ('de330000-0000-4000-8000-000000000004', 'de330000-0000-4000-8000-000000000005')
on conflict do nothing;

-- The answers to the applicability questions and the CNCS act behind each classification (as for the two persona
-- organizations in R__demo_organization_scope.sql).
insert into organization.applicability_answers (
    id, tenant_id, version, public_body, annual_balance_sheet, nis2_entity_types, critical_entity, significant_impact,
    higher_education, processes_personal_data, regular_or_risky_processing, special_or_criminal_data,
    large_scale_monitoring, large_scale_special_data, uses_ai_systems, provides_ai_systems, high_risk_area,
    interacts_or_generates_content, answered_at, updated_at
)
values
    ('de310000-0000-4000-8000-000000000003', '55555555-5555-4555-8555-555555555555', 0, false, null,
     array['FOOD'], false, false, false, true, true, false, false, false, false, false, false, false,
     now() - interval '12 days', now() - interval '12 days'),
    ('de310000-0000-4000-8000-000000000004', '88888888-8888-4888-8888-888888888888', 0, false, null,
     array['ELECTRICAL_EQUIPMENT_MANUFACTURING'], false, false, false, true, true, false, false, false, false, false, false, false,
     now() - interval '9 days', now() - interval '9 days')
on conflict do nothing;

insert into organization.cncs_qualification (id, tenant_id, version, classification, act_date, act_reference, registered_at, updated_at)
values
    ('de320000-0000-4000-8000-000000000003', '55555555-5555-4555-8555-555555555555', 0, 'IMPORTANT',
     date '2026-10-06', 'CNCS/QUAL/2026/0471', now() - interval '11 days', now() - interval '11 days'),
    ('de320000-0000-4000-8000-000000000004', '88888888-8888-4888-8888-888888888888', 0, 'IMPORTANT',
     date '2026-10-13', 'CNCS/QUAL/2026/0489', now() - interval '8 days', now() - interval '8 days')
on conflict do nothing;
