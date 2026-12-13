-- Demo organization profiles for the tenants in deploy/keycloak/alinha-realm.json (see deploy/keycloak/README.md):
-- the two persona organizations and ten more clients, so Marta's portfolio has twelve (#42).
-- Without them /api/me falls back to the tenant id as the organization name. Loaded only with the `demo` profile.
-- ON CONFLICT only on the seed's own ids, so a re-run inserts nothing twice. A NIF already taken by another organization
-- fails the start (organization_profile_nif_uq) instead of leaving a demo tenant without its profile.
--
-- Exception to RNF04 (every write recorded in the Audit Trail): this is fixture data written by Flyway, not a
-- business write by a user, so it has no actor to record and no audit.audit_event row. Only db/demo may do this,
-- and only under the `demo` profile (DemoProfileGuard keeps it off real deployments).
-- The names, contacts and NIFs are made up for the demo; any match with a real company is accidental. The NIFs pass
-- the check-digit test only because the platform validates it.
insert into organization.organization_profile (
    id, tenant_id, version, name, nif, cae, sector, subsector, services, employees, turnover,
    street, postal_code, city, phone, email, permanent_contact_name, permanent_contact_phone, registered_at, updated_at
) values
    ('de300000-0000-4000-8000-000000000001', '11111111-1111-4111-8111-111111111111', 0,
     'Componentes Águeda, Lda.', '512345678', '29320', 'industria', 'automoveis',
     'Fabrico de componentes metálicos para a indústria automóvel.', 120, 18500000,
     'Zona Industrial do Casarão, Lote 12', '3750-325', 'Águeda', '234600100', 'geral@compagueda.pt',
     'Rui Santos', '912345678', now(), now()),
    ('de300000-0000-4000-8000-000000000002', '22222222-2222-4222-8222-222222222222', 0,
     'Metalúrgica de Aveiro, S.A.', '509876544', '25110', 'outro', null,
     'Fabrico de estruturas metálicas para construção.', 260, 42000000,
     'Rua da Indústria, 45', '3800-120', 'Aveiro', '234400200', 'geral@metalaveiro.pt',
     'Ana Costa', '913456789', now(), now()),
    ('de300000-0000-4000-8000-000000000003', '33333333-3333-4333-8333-333333333333', 0,
     'Cerâmica do Vouga, Lda.', '503112232', '23411', 'outro', null,
     'Fabrico de louça e artigos de cerâmica para uso doméstico.', 85, 9200000,
     'Rua do Barro, 7', '3750-102', 'Águeda', '234610300', 'geral@ceramicavouga.pt',
     'Luísa Marques', '914567890', now(), now()),
    ('de300000-0000-4000-8000-000000000004', '44444444-4444-4444-8444-444444444444', 0,
     'Transportes Ria Express, Lda.', '504223348', '49410', 'transportes', 'rodoviario',
     'Transporte rodoviário de mercadorias na região Centro.', 64, 7800000,
     'Estrada Nacional 109, km 12', '3830-551', 'Ílhavo', '234320400', 'geral@riaexpress.pt',
     'Carlos Ramos', '915678901', now(), now()),
    ('de300000-0000-4000-8000-000000000005', '55555555-5555-4555-8555-555555555555', 0,
     'Laticínios Bairrada, S.A.', '510334458', '10510', 'alimentar', null,
     'Produção e distribuição de leite e derivados.', 140, 26000000,
     'Rua da Fábrica, 22', '3780-201', 'Anadia', '231510500', 'geral@laticiniosbairrada.pt',
     'Sofia Lopes', '916789012', now(), now()),
    ('de300000-0000-4000-8000-000000000006', '66666666-6666-4666-8666-666666666666', 0,
     'Clínica Dentária Sorriso Aveiro, Lda.', '505445565', '86230', 'saude', null,
     'Medicina dentária e ortodontia.', 22, 1900000,
     'Avenida Lourenço Peixinho, 101', '3800-167', 'Aveiro', '234380600', 'geral@sorrisoaveiro.pt',
     'Miguel Nunes', '917890123', now(), now()),
    ('de300000-0000-4000-8000-000000000007', '77777777-7777-4777-8777-777777777777', 0,
     'Software Costa Nova, Lda.', '506556670', '62030', 'tic', null,
     'Serviços geridos de informática e desenvolvimento de software para PME.', 35, 3100000,
     'Rua do Farol, 3', '3830-453', 'Ílhavo', '234390700', 'geral@costanova.pt',
     'Teresa Pinto', '918901234', now(), now()),
    ('de300000-0000-4000-8000-000000000008', '88888888-8888-4888-8888-888888888888', 0,
     'Eletro Mondego, Lda.', '517667789', '27120', 'industria', 'eletrico',
     'Fabrico de quadros elétricos e aparelhagem de comando.', 95, 14500000,
     'Zona Industrial de Taveiro, Lote 4', '3045-504', 'Coimbra', '239980800', 'geral@eletromondego.pt',
     'Paulo Vieira', '919012345', now(), now()),
    ('de300000-0000-4000-8000-000000000009', '99999999-9999-4999-8999-999999999999', 0,
     'Resíduos Centro Ambiente, S.A.', '508778891', '38110', 'residuos', null,
     'Recolha e tratamento de resíduos industriais.', 180, 31000000,
     'Rua do Ambiente, 9', '3880-728', 'Ovar', '256570900', 'geral@centroambiente.pt',
     'Helena Sousa', '961234567', now(), now()),
    ('de300000-0000-4000-8000-000000000010', 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa', 0,
     'Química Fina de Estarreja, S.A.', '509889905', '20140', 'quimicos', null,
     'Produção de químicos orgânicos de base para a indústria.', 210, 48000000,
     'Avenida da Indústria, 1', '3860-680', 'Estarreja', '234810100', 'geral@quimicafina.pt',
     'Ricardo Matos', '962345678', now(), now()),
    ('de300000-0000-4000-8000-000000000011', 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb', 0,
     'Hotel Barra Mar, Lda.', '511990014', '55111', 'outro', null,
     'Alojamento hoteleiro e restauração.', 48, 4200000,
     'Avenida Fernandes Lavrador, 50', '3830-753', 'Ílhavo', '234360200', 'geral@barramar.pt',
     'Inês Carvalho', '963456789', now(), now()),
    ('de300000-0000-4000-8000-000000000012', 'cccccccc-cccc-4ccc-8ccc-cccccccccccc', 0,
     'Moldes Marinha, Lda.', '512001120', '28960', 'industria', 'maquinas',
     'Fabrico de moldes metálicos para a indústria de plásticos.', 70, 8900000,
     'Rua dos Moldes, 15', '2430-091', 'Marinha Grande', '244560300', 'geral@moldesmarinha.pt',
     'Nuno Ferreira', '964567890', now(), now())
on conflict (id) do nothing;

-- The domains the external-surface provider checks (R__demo_providers.sql). `.example` is reserved (RFC 2606): it
-- never resolves, so a "check now" in the demo reaches nobody's servers.
update organization.organization_profile set domain = 'compagueda.example'
where id = 'de300000-0000-4000-8000-000000000001' and domain is null;
update organization.organization_profile set domain = 'metalaveiro.example'
where id = 'de300000-0000-4000-8000-000000000002' and domain is null;
