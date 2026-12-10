import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { URL } from 'node:url'
import { parse } from 'yaml'

const contract = parse(readFileSync(new URL('../contracts/openapi/alinha.yaml', import.meta.url), 'utf8'))
const generated = readFileSync(
  new URL('../frontend/packages/api-client/src/schema.generated.ts', import.meta.url),
  'utf8',
)

const resolveRef = (ref) =>
  ref
    .split('/')
    .slice(1)
    .reduce((node, key) => node?.[key], contract)

const parametersOf = (path, operation) =>
  [...(path.parameters ?? []), ...(operation.parameters ?? [])].map((parameter) =>
    parameter.$ref ? resolveRef(parameter.$ref) : parameter,
  )

test('the contract keeps the v1 conventions', () => {
  assert.equal(contract.openapi, '3.1.0')
  assert.ok(contract.paths['/api/me'])
  assert.ok(contract.paths['/api/plugins'])

  const problem = contract.components.schemas.Problem
  assert.deepEqual(problem.required, ['type', 'title', 'status'])
  assert.equal(problem.properties.status.type, 'integer')

  for (const name of [
    'BadRequest',
    'Unauthorized',
    'Forbidden',
    'NotFound',
    'Conflict',
    'UnprocessableEntity',
  ]) {
    const response = contract.components.responses[name]
    assert.equal(response.content['application/problem+json'].schema.$ref, '#/components/schemas/Problem', name)
  }

  const tenant = contract.components.parameters.Tenant
  assert.equal(tenant.in, 'header')
  assert.equal(tenant.name, 'X-Alinha-Tenant')

  assert.deepEqual(contract.components.schemas.PageMeta.required, ['page', 'pageSize', 'total'])
  for (const name of ['Page', 'PageSize']) {
    assert.equal(contract.components.parameters[name].in, 'query', name)
  }
})

test('no tenant or organization is part of a path or query', () => {
  const tenantLike = /^(tenant|tenantId|org|orgId|organization|organizationId)$/i
  const tenantInPath = /\{(tenant|tenantId|org|orgId|organization|organizationId)\}/i

  for (const [path, pathItem] of Object.entries(contract.paths)) {
    assert.doesNotMatch(path, tenantInPath, `tenant in path ${path}`)
    for (const operation of Object.values(pathItem)) {
      if (!operation || typeof operation !== 'object' || !operation.responses) continue
      for (const parameter of parametersOf(pathItem, operation)) {
        if (parameter.in === 'path' || parameter.in === 'query') {
          assert.doesNotMatch(parameter.name, tenantLike, `${parameter.name} in ${path}`)
        }
      }
    }
  }
})

test('the walking-skeleton ping is gone (alinha#222)', () => {
  assert.equal(contract.paths['/api/{plugin}/ping'], undefined)
  assert.equal(contract.components.schemas.Ping, undefined)
  assert.ok(!generated.includes('pingPlugin'))
})

test('the generated api-client exposes the v1 operations', () => {
  for (const expected of ['getMe', 'listPlugins', 'PluginManifest']) {
    assert.ok(generated.includes(expected), expected)
  }
})

test('every plugin operation documents 401 and 403', () => {
  const core = new Set(['/api/me', '/api/plugins'])
  for (const [path, item] of Object.entries(contract.paths)) {
    if (core.has(path)) continue
    for (const method of ['get', 'post', 'put', 'patch', 'delete']) {
      const operation = item[method]
      if (!operation) continue
      assert.ok(operation.responses['401'], `${method.toUpperCase()} ${path} has no 401`)
      assert.ok(operation.responses['403'], `${method.toUpperCase()} ${path} has no 403`)
    }
  }
})

test('an AI roadmap suggestion is labelled AI-generated and carries its provenance (assessment FR21, FR22)', () => {
  const suggestions = contract.components.schemas.AiSuggestions
  assert.ok(suggestions, 'AiSuggestions')
  for (const field of ['status', 'aiGenerated', 'model', 'promptVersion', 'sources', 'generatedAt', 'items', 'order']) {
    assert.ok(suggestions.required.includes(field), field)
  }
  assert.deepEqual(suggestions.properties.status.enum, ['none', 'unavailable', 'ready'])

  const item = contract.components.schemas.AiSuggestionItem
  assert.equal(item.properties.aiGenerated.const, true)
  assert.deepEqual(item.properties.decision.enum, ['pending', 'accepted', 'rejected'])
  assert.ok(generated.includes('AiSuggestionItem'))
})

const AI_SUGGESTIONS = '/api/assessment/assessments/{assessmentId}/ai-suggestions'
const okSchema = (operation) => operation.responses['200'].content['application/json'].schema.$ref

test('the consultant asks for AI suggestions and both sides read them through one resource', () => {
  const item = contract.paths[AI_SUGGESTIONS]
  assert.ok(item, AI_SUGGESTIONS)
  assert.equal(item.get.operationId, 'getAiSuggestions')
  assert.equal(item.post.operationId, 'requestAiSuggestions')
  assert.equal(item.post.requestBody, undefined, 'requestAiSuggestions takes no body')
  for (const operation of [item.get, item.post]) {
    assert.equal(okSchema(operation), '#/components/schemas/AiSuggestions', operation.operationId)
    assert.ok(operation.responses['404'] && operation.responses['409'], operation.operationId)
  }
  assert.match(item.get.description, /RESULTS_UNDER_REVIEW/)
  assert.match(item.post.description, /AI_SUGGESTIONS_CLOSED/)
})

test('the consultant discards an AI suggestion with nothing accepted, to ask for a new one', () => {
  const discard = contract.paths[AI_SUGGESTIONS].delete
  assert.equal(discard.operationId, 'discardAiSuggestions')
  assert.equal(discard.requestBody, undefined, 'discardAiSuggestions takes no body')
  assert.equal(okSchema(discard), '#/components/schemas/AiSuggestions')
  for (const status of ['401', '403', '404', '409']) assert.ok(discard.responses[status], status)
  assert.match(discard.description, /AI_SUGGESTION_HAS_ACCEPTED_ITEMS/)
  assert.match(discard.description, /AI_SUGGESTIONS_CLOSED/)
  assert.match(discard.description, /roadmap\.ai_suggestion\.discard/)
  assert.match(contract.paths[AI_SUGGESTIONS].post.description, /discardAiSuggestions/)
})

test('the consultant accepts or rejects each AI suggestion, and nothing else', () => {
  const item = contract.paths[`${AI_SUGGESTIONS}/items/{itemId}`]
  assert.ok(item, 'decision path')
  assert.equal(item.put.operationId, 'decideAiSuggestion')
  assert.equal(okSchema(item.put), '#/components/schemas/AiSuggestions')
  assert.equal(
    item.put.requestBody.content['application/json'].schema.$ref,
    '#/components/schemas/AiSuggestionDecision',
  )
  assert.deepEqual(contract.components.schemas.AiSuggestionDecision.properties.decision.enum, ['accepted', 'rejected'])
  assert.match(item.put.description, /AI_SUGGESTION_NOT_FOUND/)
  assert.match(item.put.description, /AI_SUGGESTIONS_CLOSED/)
  assert.match(item.put.description, /`pending` then counts as not accepted/, 'what validation does to pending items')
})

test('the AI suggestion contract pins the clauses the client relies on (assessment#66 enforces them)', () => {
  const { properties } = contract.components.schemas.AiSuggestions
  assert.match(properties.sources.description, /accepted items only/)
  assert.match(properties.aiGenerated.description, /exactly when `status` = `ready`/)
  assert.match(properties.order.description, /not the risk-adjusted `rank`/)
  const request = contract.paths[AI_SUGGESTIONS].post
  assert.match(request.description, /outside any transaction or lock/)
  assert.match(request.description, /proxies wait longer than that on this route \(135 s\)/)
  assert.match(request.description, /first suggestion stored is kept and returned to both/)
})
