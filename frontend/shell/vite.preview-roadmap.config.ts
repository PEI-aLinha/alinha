// LOCAL PREVIEW ONLY (not committed): the real shell and plugin, with in-memory risk-assets and roadmap APIs.
import type { Plugin } from 'vite'
import { defineConfig, mergeConfig } from 'vite'
import base from './vite.config'
import { devMe } from './dev/devSession'

const bands = [
  { level: 'low', minScore: 1, maxScore: 2 },
  { level: 'medium', minScore: 3, maxScore: 4 },
  { level: 'high', minScore: 6, maxScore: 9 },
]
const matrix = {
  likelihood: [
    { value: 1, label: 'Baixa', description: 'Pouco provável: não aconteceu nos últimos anos.' },
    { value: 2, label: 'Média', description: 'Pode acontecer: já aconteceu a empresas parecidas.' },
    { value: 3, label: 'Alta', description: 'Provável: há sinais ou já aconteceu cá.' },
  ],
  impact: [
    { value: 1, label: 'Baixo', description: 'Incómodo, resolve-se no próprio dia.' },
    { value: 2, label: 'Médio', description: 'Atrasa o trabalho ou custa dinheiro, sem parar a empresa.' },
    { value: 3, label: 'Alto', description: 'Para a produção ou a faturação, ou expõe dados pessoais.' },
  ],
  bands,
}
const now = '2026-11-28T10:00:00Z'
const asset = (id: string, name: string, type: string, criticality: string) =>
  ({ id, version: 0, name, type, description: null, owner: 'Informática', criticality, serviceIds: [], createdAt: now, updatedAt: now })
const assets = [
  asset('a1', 'Servidor de produção', 'server', 'high'),
  asset('a2', 'ERP (faturação)', 'application', 'high'),
  asset('a3', 'Rede da fábrica', 'ot-system', 'medium'),
  asset('a4', 'Correio eletrónico', 'cloud-service', 'medium'),
]
const owners = [
  { id: '11111111-1111-4111-8111-111111111111', name: 'Rui Santos' },
  { id: '22222222-2222-4222-8222-222222222222', name: 'Pedro Almeida' },
]
const levelOf = (score: number) => bands.find((b) => score >= b.minScore && score <= b.maxScore)?.level ?? 'high'
let seq = 10
const make = (r: Record<string, unknown>) => {
  const likelihood = r.likelihood as number, impact = r.impact as number
  return {
    id: `r${seq++}`, version: 0, assetId: null, vulnerability: null, treatment: null, ownerId: null, acceptanceJustification: null, plainLanguage: null, actionIds: [],
    createdAt: now, updatedAt: now, ...r, score: likelihood * impact, level: levelOf(likelihood * impact),
  }
}
let risks = [
  make({ threat: 'Ransomware cifra o servidor de produção', assetId: 'a1', vulnerability: 'Cópias de segurança no mesmo servidor', likelihood: 2, impact: 3, treatment: 'mitigate', actionIds: ['act-mfa', 'act-backups'], ownerId: owners[0].id, plainLanguage: 'Um vírus pode bloquear o servidor e parar a produção durante dias.' }),
  make({ threat: 'Acesso ao ERP sem autenticação forte', assetId: 'a2', likelihood: 2, impact: 2, ownerId: owners[0].id }),
  make({ threat: 'Paragem da rede da fábrica por malware', assetId: 'a3', likelihood: 1, impact: 3, treatment: 'accept', acceptanceJustification: 'A rede da fábrica está isolada; o custo de a segmentar mais é maior do que o impacto previsto. Revemos na revisão trimestral.' }),
  make({ threat: 'Phishing aos colaboradores', likelihood: 2, impact: 1, treatment: 'mitigate', actionIds: ['act-training'], ownerId: owners[1].id }),
  make({ threat: 'Conta de email partilhada', assetId: 'a4', likelihood: 1, impact: 2 }),
]
const baseActions = [
  { id: 'act-policy', controlId: 'GR.PP-1-B', title: 'Aprovar a Política de Cibersegurança', priority: 'high', owner: 'responsible', dueOn: '2026-12-30', legalReferences: ['Regulamento 756/2026, anexos I e III, GR.PP-1'], evidence: [], proposed: false },
  { id: 'act-incident', controlId: 'GR.PP-2-B', title: 'Escrever o plano de resposta a incidentes', priority: 'high', owner: 'responsible', dueOn: '2026-12-30', legalReferences: ['Regulamento 756/2026, anexos I e III, GR.PP-2'], evidence: [], proposed: false },
  { id: 'act-mfa', controlId: 'PR.GA-3-B', title: 'Ativar dois fatores no acesso remoto e de administração', priority: 'medium', owner: 'technical', dueOn: '2027-02-28', legalReferences: ['Regulamento 756/2026, anexos I e III, PR.GA-3'], evidence: [], proposed: false },
  { id: 'act-backups', controlId: 'PR.SD-5-B', title: 'Fazer e testar cópias de segurança', priority: 'medium', owner: 'technical', dueOn: '2027-02-28', legalReferences: ['Regulamento 756/2026, anexos I e III, PR.SD-5'], evidence: [], proposed: false },
  { id: 'act-training', controlId: 'PR.FC-1-B', title: 'Sensibilizar todos para a cibersegurança', priority: 'low', owner: 'responsible', dueOn: '2027-05-29', legalReferences: ['Regulamento 756/2026, anexos I e III, PR.FC-1'], evidence: [], proposed: false },
]
let actions = [...baseActions]
const LEVEL = { low: 1, medium: 2, high: 3 } as Record<string, number>
// The assessment plugin's ranking rule (roadmap-ranking/1), over the in-memory register.
const roadmap = () => {
  const linked = (id: string) => risks.filter((r) => r.treatment === 'mitigate' && (r.actionIds as string[]).includes(id))
    .map((r) => ({ riskId: r.id, level: r.level, title: r.threat, plainLanguage: r.plainLanguage }))
    .sort((a, b) => LEVEL[b.level] - LEVEL[a.level])
  const ranked = actions.map((a, i) => ({ ...a, baseRank: i + 1, linkedRisks: linked(a.id) }))
    .sort((a, b) => (LEVEL[b.linkedRisks[0]?.level] ?? 0) - (LEVEL[a.linkedRisks[0]?.level] ?? 0) || a.baseRank - b.baseRank)
    .map((a, i) => ({ ...a, rank: i + 1 }))
  return { id: 'rm1', assessmentId: 'as1', generatedAt: now, rankingVersion: 'roadmap-ranking/1', actions: ranked }
}
const sorted = () => [...risks].sort((a, b) => b.score - a.score || b.updatedAt.localeCompare(a.updatedAt))

function mockApi(): Plugin {
  return {
    name: 'preview-risk-assets',
    apply: 'serve',
    configureServer(server) {
      server.middlewares.use((req, res, next) => {
        const url = new URL(req.url ?? '/', 'http://x')
        const path = url.pathname
        if (!path.startsWith('/api/')) return next()
        const send = (status: number, body: unknown) => {
          res.statusCode = status
          res.setHeader('Content-Type', status >= 400 ? 'application/problem+json' : 'application/json')
          res.end(JSON.stringify(body))
        }
        const role = process.env.PREVIEW_ROLE === 'responsible' ? 'responsible' : 'consultant'
        if (path === '/api/me') {
          const me = devMe(role)
          // Real grants of RiskAssetsPlugin (the dev fake's list predates them).
          me.permissions = role === 'responsible' ? [...me.permissions, 'risk:read'] : [...me.permissions, 'roadmap:read', 'roadmap:edit']
          return send(200, me)
        }
        const body = () => new Promise<Record<string, unknown>>((ok) => {
          let raw = ''
          req.on('data', (c) => { raw += c })
          req.on('end', () => ok(raw ? JSON.parse(raw) : {}))
        })
        const pageOf = (items: unknown[]) => {
          const page = Number(url.searchParams.get('page') ?? 0), size = Number(url.searchParams.get('pageSize') ?? 20)
          return { items: items.slice(page * size, page * size + size), page, pageSize: size, total: items.length }
        }
        const invalid = (b: Record<string, unknown>) => {
          const errors = []
          if (!String(b.threat ?? '').trim()) errors.push({ field: 'threat', message: 'Descreva o que pode acontecer.' })
          if (b.likelihood == null) errors.push({ field: 'likelihood', message: 'Escolha a probabilidade.' })
          if (b.impact == null) errors.push({ field: 'impact', message: 'Escolha o impacto.' })
          const ids = (b.actionIds as string[] | undefined) ?? []
          if (b.treatment === 'mitigate' && ids.length === 0) errors.push({ field: 'actionIds', message: 'Para mitigar, ligue pelo menos uma ação do roadmap (ou proponha uma nova).' })
          if (b.treatment !== 'mitigate' && ids.length > 0) errors.push({ field: 'actionIds', message: 'Só se ligam ações do roadmap a riscos a mitigar.' })
          return errors.length ? { code: 'VALIDATION_FAILED', detail: 'Há dados por corrigir.', errors } : null
        }
        if (path === '/api/audit/events') {
          const at = (d: string) => `2026-11-${d}Z`
          return send(200, { items: [
            { id: 'e2', actor: 'dev-consultant', action: 'risk.updated', entityType: 'risk', entityId: url.searchParams.get('entityId'), details: { changed: ['likelihood', 'treatment'], levelBefore: 'medium', level: 'high' }, provenance: null, occurredAt: at('28T15:41:00') },
            { id: 'e1', actor: 'other-consultant', action: 'risk.registered', entityType: 'risk', entityId: url.searchParams.get('entityId'), details: { level: 'medium', assetId: 'a1' }, provenance: null, occurredAt: at('20T10:02:00') },
          ], page: 0, pageSize: 50, total: 2 })
        }
        if (path === '/api/assessment/roadmap') {
          if (role !== 'consultant') return send(403, { code: 'FORBIDDEN', detail: 'Sem permissão.' })
          return send(200, roadmap())
        }
        if (path === '/api/assessment/roadmap/actions' && req.method === 'POST') {
          return void body().then((b) => {
            const title = String(b.title ?? '').trim()
            if (title.length < 5) return send(422, { code: 'VALIDATION_FAILED', detail: 'Há dados por corrigir.', errors: [{ field: 'title', message: 'Descreva a ação em poucas palavras.' }] })
            const action = { id: `act-new-${seq++}`, controlId: null, title, priority: 'low', owner: 'responsible', dueOn: null, legalReferences: [], evidence: [], proposed: true }
            actions = [...actions, action]
            send(201, roadmap().actions.find((a) => a.id === action.id))
          })
        }
        if (path === '/api/risk-assets/risk-matrix') return send(200, matrix)
        if (path === '/api/risk-assets/risk-owners') return send(200, owners)
        if (path === '/api/risk-assets/assets') return send(200, pageOf(assets))
        if (path === '/api/risk-assets/risks' && req.method === 'GET') return send(200, pageOf(sorted()))
        if (path === '/api/risk-assets/risks' && req.method === 'POST') {
          return void body().then((b) => {
            const problem = invalid(b)
            if (problem) return send(422, problem)
            const created = make(b)
            risks = [...risks, created]
            send(201, created)
          })
        }
        const one = path.match(/^\/api\/risk-assets\/risks\/([^/]+)$/)
        if (one && req.method === 'PUT') {
          return void body().then((b) => {
            const current = risks.find((r) => r.id === one[1])
            if (!current) return send(404, { code: 'RISK_NOT_FOUND', detail: 'Este risco não existe ou foi removido.' })
            if (b.version !== current.version) {
              return send(409, { code: 'VERSION_CONFLICT', detail: 'O risco foi alterado entretanto. Recarregue a página e volte a fazer as alterações.' })
            }
            const problem = invalid(b)
            if (problem) return send(422, problem)
            const { version: _v, ...data } = b
            const next = { ...make({ ...current, ...data }), id: current.id, version: current.version + 1, updatedAt: new Date().toISOString() }
            risks = risks.map((r) => (r.id === current.id ? next : r))
            send(200, next)
          })
        }
        // Lets a test of the 409: bump a risk's version as if someone else saved it.
        if (path === '/api/preview/bump') {
          risks = risks.map((r, i) => (i === 0 ? { ...r, version: r.version + 1 } : r))
          return send(200, {})
        }
        send(404, { code: 'NOT_IN_PREVIEW', detail: 'Não existe nesta pré-visualização.' })
      })
    },
  }
}

export default defineConfig((env) => {
  const resolved = typeof base === 'function' ? base(env) : base
  return mergeConfig({ ...resolved, plugins: [mockApi(), ...(resolved.plugins ?? []).filter((p) => p && (p as Plugin).name !== 'alinha-dev-session')] }, {
    server: { port: Number(process.env.PREVIEW_PORT ?? 5180), strictPort: true, proxy: {} },
  })
})
