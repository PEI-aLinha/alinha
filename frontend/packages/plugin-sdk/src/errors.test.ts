import { describe, expect, it } from 'vitest'
import {
  AI_UNAVAILABLE, ERROR_MESSAGES, errorMessage, fieldErrors, isAiUnavailable, isPermissionRefusal, isStalePage, NetworkError,
} from './errors'
import { ApiError, type Problem } from './index'

/** An ApiError carrying a Problem Details body, already checked by the shell (`readProblem`). */
const withProblem = (status: number, problem: Problem): ApiError => new ApiError(status, '/x', undefined, problem)

describe('errorMessage', () => {
  it.each([
    [400, ERROR_MESSAGES.badRequest],
    [422, ERROR_MESSAGES.badRequest],
    [401, ERROR_MESSAGES.unauthenticated],
    [403, ERROR_MESSAGES.forbidden],
    [404, ERROR_MESSAGES.notFound],
    [410, ERROR_MESSAGES.notFound],
    [409, ERROR_MESSAGES.conflict],
    [412, ERROR_MESSAGES.conflict],
    [413, ERROR_MESSAGES.tooLarge],
    [429, ERROR_MESSAGES.tooManyRequests],
    [500, ERROR_MESSAGES.unavailable],
    [503, ERROR_MESSAGES.unavailable],
    [418, ERROR_MESSAGES.unexpected],
  ])('maps HTTP %i to a plain message', (status, expected) => {
    expect(errorMessage(new ApiError(status, '/x'))).toBe(expected)
  })

  it('a 429 with Retry-After says how long to wait', () => {
    expect(errorMessage(new ApiError(429, '/x', undefined, undefined, { retryAfter: 30 }))).toBe(
      'Fez muitos pedidos seguidos. Tente de novo dentro de 30 segundos.',
    )
    expect(errorMessage(new ApiError(429, '/x', undefined, undefined, { retryAfter: 1 }))).toBe(
      'Fez muitos pedidos seguidos. Tente de novo dentro de 1 segundo.',
    )
  })

  it.each([
    [0, 'instantes'],
    [119, '119 segundos'],
    [120, '2 minutos'],
    [3601, '61 minutos'],
  ])('says a wait of %i seconds as "%s"', (seconds, wait) => {
    expect(errorMessage(new ApiError(429, '/x', undefined, undefined, { retryAfter: seconds }))).toBe(
      `Fez muitos pedidos seguidos. Tente de novo dentro de ${wait}.`,
    )
  })

  it('the wait wins over the detail of a plain rate limit, as the BFF sends it', () => {
    const problem = { code: 'TOO_MANY_REQUESTS', detail: ERROR_MESSAGES.tooManyRequests }
    const error = new ApiError(429, '/x', undefined, problem, { retryAfter: 30 })
    expect(errorMessage(error)).toBe('Fez muitos pedidos seguidos. Tente de novo dentro de 30 segundos.')
    expect(errorMessage(withProblem(429, problem))).toBe(ERROR_MESSAGES.tooManyRequests)
  })

  it.each([
    [429, 'TOO_MANY_INVITATIONS'],
    [429, 'TOO_MANY_REGISTRATIONS'],
    [503, 'IDENTITY_UNAVAILABLE'],
    [503, 'REGISTRATION_BUSY'],
  ])('a %i %s keeps its detail and says the wait after it', (status, code) => {
    const error = new ApiError(status, '/x', undefined, { code, detail: 'Não foi possível agora.' }, { retryAfter: 3600 })
    expect(errorMessage(error)).toBe('Não foi possível agora. Pode tentar de novo dentro de 60 minutos.')
    expect(errorMessage(withProblem(status, { code, detail: 'Não foi possível agora.' }))).toBe('Não foi possível agora.')
  })

  it('a rate limit with its own code keeps its detail', () => {
    const problem = { code: 'SCAN_LIMIT', detail: 'Foram feitos demasiados registos.' }
    const error = new ApiError(429, '/x', undefined, problem, { retryAfter: 30 })
    expect(errorMessage(error)).toBe('Foram feitos demasiados registos.')
  })

  it.each([undefined, 'SERVICE_UNAVAILABLE'])('a plain 503 (code %s) with Retry-After says how long to wait', (code) => {
    const problem = code ? { code, detail: ERROR_MESSAGES.unavailable } : undefined
    const error = new ApiError(503, '/x', undefined, problem, { retryAfter: 30 })
    expect(errorMessage(error)).toBe('O serviço está com dificuldades. Tente de novo dentro de 30 segundos.')
  })

  it('a 503 with its own code keeps its detail', () => {
    const problem = { code: 'COLLECTOR_DOWN', detail: 'O serviço de contas não respondeu.' }
    const error = new ApiError(503, '/x', undefined, problem, { retryAfter: 60 })
    expect(errorMessage(error)).toBe('O serviço de contas não respondeu.')
  })

  it('a refused CSRF token without a detail asks to reload the page', () => {
    const error = withProblem(403, { code: 'CSRF_INVALID' })
    expect(isStalePage(error)).toBe(true)
    expect(errorMessage(error)).toBe(ERROR_MESSAGES.stalePage)
    expect(isStalePage(new ApiError(403, '/x'))).toBe(false)
    expect(isStalePage(withProblem(409, { code: 'CSRF_INVALID' }))).toBe(false)
  })

  it('a 403 with a body that is not Problem Details is not explained as a missing permission', () => {
    const error = new ApiError(403, '/x', undefined, undefined, { hasForeignBody: true })
    expect(isPermissionRefusal(error)).toBe(false)
    expect(errorMessage(error)).toBe(ERROR_MESSAGES.refused)
  })

  it('a refused CSRF token is not a permission refusal, and says what the server said', () => {
    const error = withProblem(403, { code: 'CSRF_INVALID', detail: 'Recarregue a página.' })
    expect(isPermissionRefusal(error)).toBe(false)
    expect(errorMessage(error)).toBe('Recarregue a página.')
  })

  it('a 403 with no body or a coded problem is a permission refusal', () => {
    expect(isPermissionRefusal(new ApiError(403, '/x'))).toBe(true)
    expect(isPermissionRefusal(withProblem(403, { code: 'TENANT_FORBIDDEN' }))).toBe(true)
    expect(isPermissionRefusal(new ApiError(404, '/x'))).toBe(false)
    expect(isPermissionRefusal(new Error('x'))).toBe(false)
  })

  it('uses the detail of an aLinha problem (one with a code)', () => {
    const error = withProblem(409, { code: 'NIF_ALREADY_REGISTERED', detail: 'Já existe uma organização com este NIF.' })
    expect(errorMessage(error)).toBe('Já existe uma organização com este NIF.')
  })

  it('ignores a detail without a code, which may be a technical English default', () => {
    const error = withProblem(405, { detail: "Request method 'PUT' is not supported." })
    expect(errorMessage(error)).toBe(ERROR_MESSAGES.unexpected)
  })

  it('ignores an empty detail', () => {
    expect(errorMessage(withProblem(403, { code: 'X', detail: '  ' }))).toBe(ERROR_MESSAGES.forbidden)
  })

  it('reports a NetworkError as a connection problem', () => {
    const error = new NetworkError('/x', { cause: new TypeError('Failed to fetch') })
    expect(errorMessage(error)).toBe(ERROR_MESSAGES.network)
    expect(error.message).toBe('No response from /api/x')
  })

  it('does not blame the connection for a TypeError from a bug', () => {
    expect(errorMessage(new TypeError("Cannot read properties of undefined (reading 'x')"))).toBe(ERROR_MESSAGES.unexpected)
  })

  it.each([new Error('boom'), 'boom', null])('falls back to a generic message for %j', (error) => {
    expect(errorMessage(error)).toBe(ERROR_MESSAGES.unexpected)
  })
})

describe('fieldErrors', () => {
  it('returns the first message for each field', () => {
    const error = withProblem(400, {
      errors: [
        { field: 'nif', message: 'O NIF tem 9 dígitos.' },
        { field: 'nif', message: 'Segunda mensagem.' },
        { field: 'name', message: 'Indique o nome.' },
      ],
    })
    expect(fieldErrors(error)).toEqual({ nif: 'O NIF tem 9 dígitos.', name: 'Indique o nome.' })
  })

  it('keeps field names that are also Object properties', () => {
    const error = withProblem(400, {
      errors: [
        { field: 'constructor', message: 'A' },
        { field: 'toString', message: 'B' },
        { field: '__proto__', message: 'C' },
      ],
    })
    const result = fieldErrors(error)
    expect(Object.keys(result)).toEqual(['constructor', 'toString', '__proto__'])
    expect(result.constructor).toBe('A')
    expect(Object.getPrototypeOf(result)).toBe(Object.prototype)
  })

  it('is empty without validation errors', () => {
    expect(fieldErrors(withProblem(400, { code: 'X' }))).toEqual({})
    expect(fieldErrors(new ApiError(400, '/x'))).toEqual({})
    expect(fieldErrors(new Error('x'))).toEqual({})
  })
})

describe('isAiUnavailable', () => {
  it('is true for the core\'s 503 AI_UNAVAILABLE', () => {
    expect(isAiUnavailable(withProblem(503, { code: AI_UNAVAILABLE, detail: 'As sugestões de IA não estão disponíveis.' }))).toBe(true)
  })

  it.each([
    ['another 503', withProblem(503, { code: 'OTHER' })],
    ['a 503 without a problem', new ApiError(503, '/x')],
    ['the code on another status', withProblem(500, { code: AI_UNAVAILABLE })],
    ['a network error', new NetworkError('/x')],
    ['anything else', new Error('x')],
  ])('is false for %s', (_, error) => {
    expect(isAiUnavailable(error)).toBe(false)
  })
})
