// ApiError stays in index.ts (the contract with the shell); it is only used when a function runs, so the
// circular import is safe.
import { ApiError, type Problem } from './index'

/**
 * Turns any error from `host.api` (or a query or mutation) into a short message in plain European Portuguese,
 * ready to show to the user. Pages show this, never `error.message`, which is technical and in English.
 *
 * A 429 or 503 with `Retry-After` says how long to wait: instead of a plain problem's sentence, after the `detail` of
 * the core's own limits and outages, and not at all for any other specific problem.
 * Otherwise, when the backend sends an aLinha Problem Details body (ADR 0003: it has a `code`, and `detail` is
 * written for the user in Portuguese), its `detail` is used. Without one the message depends on the HTTP status.
 * A 403 that is not a permission refusal (see [isPermissionRefusal]) asks to reload the page: it is stale
 * ([isStalePage]) or something else refused the request, and sending it again as it is gets the same answer.
 */
export function errorMessage(error: unknown): string {
  const wait = plainWaitMessage(error)
  if (wait) return wait
  const problem = problemOf(error)
  if (problem?.code && problem.detail?.trim()) return withCoreWait(error, problem.detail)
  if (isStalePage(error)) return ERROR_MESSAGES.stalePage
  if (error instanceof ApiError && error.status === 403 && !isPermissionRefusal(error)) return ERROR_MESSAGES.refused
  if (error instanceof ApiError) return messageForStatus(error.status)
  if (error instanceof NetworkError) return ERROR_MESSAGES.network
  return ERROR_MESSAGES.unexpected
}

/** The code of a 403 that refuses a request without a valid CSRF token: the page is stale, the person is allowed. */
const CSRF_INVALID = 'CSRF_INVALID'

/**
 * Whether the person is not allowed to do this: a 403 with Problem Details or with no body at all. A 403 with some
 * other body (a CSRF "Access Denied" in plain text, a proxy's page) or with `CSRF_INVALID` says nothing about
 * permissions.
 */
export function isPermissionRefusal(error: unknown): boolean {
  if (!(error instanceof ApiError) || error.status !== 403) return false
  return !error.hasForeignBody && !isStalePage(error)
}

/** Whether the page is out of date (a refused CSRF token): asking again fails the same way, reloading the page fixes it. */
export function isStalePage(error: unknown): boolean {
  return error instanceof ApiError && error.status === 403 && error.problem?.code === CSRF_INVALID
}

/**
 * Validation errors from the backend, by field (`{ nif: 'O NIF tem 9 dígitos.' }`), to show next to each input.
 * Empty when the error has none. If a field has several messages, the first one wins.
 */
export function fieldErrors(error: unknown): Record<string, string> {
  // A Map, not a plain object: field names come from the server, and `constructor` or `__proto__` must stay data.
  const byField = new Map<string, string>()
  for (const { field, message } of problemOf(error)?.errors ?? []) {
    if (!byField.has(field)) byField.set(field, message)
  }
  return Object.fromEntries(byField)
}

/**
 * The request never got an answer (no connection, server unreachable, blocked by the browser). The shell throws it
 * when `fetch` itself fails, so [errorMessage] only blames the connection for real network failures, never for a
 * bug that happens to be a TypeError.
 */
export class NetworkError extends Error {
  readonly path: string

  constructor(path: string, options?: { cause?: unknown }) {
    super(`No response from /api${path}`, options)
    this.name = 'NetworkError'
    this.path = path
  }
}

/** The `code` the core sends when the AI Service is down or slow (#35). */
export const AI_UNAVAILABLE = 'AI_UNAVAILABLE'

/**
 * True when [error] says the AI suggestions are not available right now (503 `AI_UNAVAILABLE`, #35). The page then
 * keeps its deterministic result and shows `AiUnavailableNotice` from `@alinha/ui`: the AI never blocks a task.
 */
export function isAiUnavailable(error: unknown): boolean {
  return error instanceof ApiError && error.status === 503 && problemOf(error)?.code === AI_UNAVAILABLE
}

/**
 * Statuses whose wait `Retry-After` gives, each with the code the platform sends when it has nothing of its own to say
 * (the BFF's rate limit, the core's plain 503). That problem's `detail` cannot know the wait, so `Retry-After` wins.
 */
const PLAIN_WAITS: Record<number, { code: string; what: string }> = {
  429: { code: 'TOO_MANY_REQUESTS', what: 'Fez muitos pedidos seguidos.' },
  503: { code: 'SERVICE_UNAVAILABLE', what: 'O serviço está com dificuldades.' },
}

/** The core's limits and outages: their `detail` says what happened, `Retry-After` how long to wait. */
const CORE_WAIT_CODES: ReadonlySet<string> = new Set([
  'TOO_MANY_INVITATIONS', 'TOO_MANY_REGISTRATIONS', 'IDENTITY_UNAVAILABLE', 'REGISTRATION_BUSY',
])

/** From this wait on, minutes read better than seconds. */
const WAIT_IN_MINUTES_FROM_SECONDS = 120

/** Default messages. Plain language: say what happened and what the person can do, without technical terms. */
export const ERROR_MESSAGES = {
  badRequest: 'Alguns dados não estão corretos. Reveja-os e tente de novo.',
  unauthenticated: 'A sua sessão terminou. Entre novamente para continuar.',
  forbidden: 'Não tem permissão para fazer isto.',
  notFound: 'Não encontrámos o que procura. Pode ter sido apagado.',
  conflict: 'Estes dados foram alterados entretanto. Atualize a página e tente de novo.',
  tooLarge: 'O ficheiro é demasiado grande.',
  tooManyRequests: `${PLAIN_WAITS[429].what} Aguarde um pouco e tente de novo.`,
  unavailable: `${PLAIN_WAITS[503].what} Tente de novo dentro de alguns minutos.`,
  stalePage: 'A página está desatualizada. Recarregue a página e tente de novo.',
  refused: 'O pedido foi recusado. Recarregue a página e tente de novo.',
  network: 'Não foi possível ligar ao serviço. Verifique a sua ligação à internet.',
  unexpected: 'Ocorreu um erro inesperado. Tente de novo.',
} as const

/** The message with the wait, for a plain 429 or 503 that has `Retry-After`; undefined for anything else. */
function plainWaitMessage(error: unknown): string | undefined {
  if (!(error instanceof ApiError) || error.retryAfter === undefined) return undefined
  const plain = PLAIN_WAITS[error.status]
  const code = error.problem?.code
  if (!plain || (code && code !== plain.code)) return undefined
  return `${plain.what} Tente de novo dentro de ${waitFor(error.retryAfter)}.`
}

/** The `detail`, followed by the wait when it is one of the core's limits or outages and has `Retry-After`. */
function withCoreWait(error: unknown, detail: string): string {
  if (!(error instanceof ApiError) || error.retryAfter === undefined) return detail
  if (!CORE_WAIT_CODES.has(error.problem?.code ?? '')) return detail
  return `${detail} Pode tentar de novo dentro de ${waitFor(error.retryAfter)}.`
}

/** `Retry-After` in words; 0 (or a date already past) means the wait is over. */
function waitFor(seconds: number): string {
  if (seconds <= 0) return 'instantes'
  if (seconds >= WAIT_IN_MINUTES_FROM_SECONDS) return `${Math.ceil(seconds / 60)} minutos`
  return seconds === 1 ? '1 segundo' : `${seconds} segundos`
}

function messageForStatus(status: number): string {
  if (status === 400 || status === 422) return ERROR_MESSAGES.badRequest
  if (status === 401) return ERROR_MESSAGES.unauthenticated
  if (status === 403) return ERROR_MESSAGES.forbidden
  if (status === 404 || status === 410) return ERROR_MESSAGES.notFound
  if (status === 409 || status === 412) return ERROR_MESSAGES.conflict
  if (status === 413) return ERROR_MESSAGES.tooLarge
  if (status === 429) return ERROR_MESSAGES.tooManyRequests
  if (status >= 500) return ERROR_MESSAGES.unavailable
  return ERROR_MESSAGES.unexpected
}

/** The Problem Details body attached to an ApiError, if any. The shell has already checked its fields' types. */
function problemOf(error: unknown): Problem | undefined {
  return error instanceof ApiError ? error.problem : undefined
}
