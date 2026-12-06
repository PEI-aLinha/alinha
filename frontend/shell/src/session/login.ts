/**
 * Sends the browser to the BFF login (OIDC with Keycloak, issue #14) and remembers where to come back.
 * A second 401 right after a login attempt shows an error instead of redirecting again, so a broken
 * session never turns into a redirect loop.
 *
 * The address to come back to is kept in localStorage, for [RETURN_TTL_MS] only: a new account's login can end in
 * another tab (the link that verifies its email), and the address may hold a secret such as an invitation token
 * (organization#45). It is read once the session is active and forgotten at once.
 */
export const LOGIN_PATH = '/oauth2/authorization/keycloak'

/**
 * The onboarding area is only for accounts that have no organization yet. Without a session, whoever opens one of its
 * pages (an invitation link above all) most likely has no account: the BFF opens Keycloak's registration page
 * (`?signup`), which still links to the login (ADR 0007).
 */
const SIGN_UP_AREA = '/onboarding/'
const loginPathFor = (returnTo: string) => (returnTo.startsWith(SIGN_UP_AREA) ? `${LOGIN_PATH}?signup` : LOGIN_PATH)

const ATTEMPT_KEY = 'alinha.login-attempt'
const RETURN_KEY = 'alinha.return-to'
const ATTEMPT_WINDOW_MS = 60_000
/** Long enough to create an account and verify its email, short enough not to bring back an old page later. */
const RETURN_TTL_MS = 30 * 60_000

function storage(): Storage | null {
  try {
    return window.sessionStorage
  } catch {
    return null
  }
}

function sharedStorage(): Storage | null {
  try {
    return window.localStorage
  } catch {
    return null
  }
}

interface SavedReturn { path: string; at: number }

function readReturn(): SavedReturn | null {
  try {
    const saved: unknown = JSON.parse(sharedStorage()?.getItem(RETURN_KEY) ?? 'null')
    if (typeof saved !== 'object' || saved === null) return null
    const { path, at } = saved as Partial<SavedReturn>
    return typeof path === 'string' && typeof at === 'number' ? { path, at } : null
  } catch {
    return null
  }
}

/** Only same-origin paths ("/x", never "//host" or "https://...") are kept as a return address. */
export const isSafeReturnPath = (path: string | null): path is string =>
  !!path && path.startsWith('/') && !path.startsWith('//') && !path.startsWith('/\\')

export const login = {
  /** True when the last login attempt was less than a minute ago. */
  recentlyAttempted(now: number = Date.now()): boolean {
    const at = Number(storage()?.getItem(ATTEMPT_KEY))
    return Number.isFinite(at) && at > 0 && now - at < ATTEMPT_WINDOW_MS
  },

  go(returnTo: string = window.location.pathname + window.location.search + window.location.hash): void {
    const s = storage()
    s?.setItem(ATTEMPT_KEY, String(Date.now()))
    // Home or an unsafe address: drop any address an earlier attempt saved, so it cannot win after this login.
    const shared = sharedStorage()
    if (isSafeReturnPath(returnTo) && returnTo !== '/') {
      shared?.setItem(RETURN_KEY, JSON.stringify({ path: returnTo, at: Date.now() } satisfies SavedReturn))
    } else {
      shared?.removeItem(RETURN_KEY)
    }
    window.location.assign(loginPathFor(returnTo))
  },

  /** Address saved before the login in the last 30 minutes, if any. Read-only, so it is safe to call during render. */
  returnPath(now: number = Date.now()): string | null {
    const saved = readReturn()
    if (!saved || now - saved.at >= RETURN_TTL_MS) return null
    return isSafeReturnPath(saved.path) ? saved.path : null
  },

  /** Called once the session is active: forgets the attempt and the saved address. */
  succeeded(): void {
    storage()?.removeItem(ATTEMPT_KEY)
    sharedStorage()?.removeItem(RETURN_KEY)
  },

  reset(): void {
    storage()?.removeItem(ATTEMPT_KEY)
  },
}

const REAUTH_KEY = 'alinha.reauthenticated-at'
/** How long after a re-authentication an unchanged session still counts as "not updated yet". */
const REAUTH_WINDOW_MS = 5 * 60_000

const reauthListeners = new Set<() => void>()

/**
 * Remembers that the page asked for a fresh token (`host.reauthenticate`) and the session still had no organization,
 * so the onboarding can tell "the new organization is not in the token yet" from a first visit. Components follow it
 * with `useSyncExternalStore(reauthentication.subscribe, reauthentication.recent)`.
 */
export const reauthentication = {
  started(now: number = Date.now()): void {
    storage()?.setItem(REAUTH_KEY, String(now))
    reauthListeners.forEach((listener) => listener())
  },

  /** True when a re-authentication started in the last few minutes. Read-only, so it is safe to call during render. */
  recent(now: number = Date.now()): boolean {
    const at = Number(storage()?.getItem(REAUTH_KEY))
    return Number.isFinite(at) && at > 0 && now - at < REAUTH_WINDOW_MS
  },

  forget(): void {
    storage()?.removeItem(REAUTH_KEY)
    reauthListeners.forEach((listener) => listener())
  },

  subscribe(listener: () => void): () => void {
    reauthListeners.add(listener)
    return () => reauthListeners.delete(listener)
  },
}
