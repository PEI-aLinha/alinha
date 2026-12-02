import { ApiError } from '@alinha/plugin-sdk'

/** Problem code of the app's 403 for an organization the token does not hold (TenantContext, ADR 0002). */
export const TENANT_FORBIDDEN = 'TENANT_FORBIDDEN'

/**
 * A 403 saying the token no longer holds the organization: `TENANT_FORBIDDEN`, or a 403 with no Problem code at all
 * (the app answered an empty 403 before Problem Details). A 403 with another code (a missing permission, a stale
 * CSRF token) is not one: a fresh token would not change it.
 */
export function isTenantForbidden(error: unknown): boolean {
  // TODO(#264): once the app answers every tenant refusal with Problem Details, drop the `code === undefined` case,
  // which also matches an empty 403 from a missing permission or from a proxy.
  if (!(error instanceof ApiError) || error.status !== 403) return false
  const code = error.problem?.code
  return code === undefined || code === TENANT_FORBIDDEN
}

/** How long after a refresh another refusal is left alone, so a 403 that a fresh token does not fix cannot loop. */
export const REFRESH_COOLDOWN_MS = 30_000

interface SessionRefreshOptions {
  /** Asks the BFF for a fresh token (`POST /auth/refresh`). */
  refresh: () => Promise<unknown>
  /** Asks `/api/me` again: the layouts re-route on the new organization list. */
  reloadSession: () => Promise<unknown>
  cooldownMs?: number
  now?: () => number
}

/**
 * Refreshes the session after the app refuses an organization (#218): a fresh token, then `/api/me` again, so a
 * client removed from a consultant leaves the switcher and its pages show "no access" instead of a failure. Several
 * refusals at once share one refresh, and none starts again within the cooldown. The session is reloaded even when
 * the refresh fails: if the BFF ended the session, `/api/me` answers 401 and SessionGate goes to the login.
 */
export function createSessionRefresh({
  refresh,
  reloadSession,
  cooldownMs = REFRESH_COOLDOWN_MS,
  now = Date.now,
}: SessionRefreshOptions): () => Promise<void> {
  let running: Promise<void> | null = null
  let finishedAt = Number.NEGATIVE_INFINITY

  const run = async () => {
    try {
      await refresh()
    } catch {
      // Nothing to do here: reloading the session below tells whether it is still there.
    }
    await reloadSession()
  }

  return () => {
    if (running) return running
    if (now() - finishedAt < cooldownMs) return Promise.resolve()
    running = run().finally(() => {
      running = null
      finishedAt = now()
    })
    return running
  }
}
