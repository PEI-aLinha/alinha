import type { FrontendPlugin } from '@alinha/plugin-sdk'
import { login, reauthentication } from './login'

export const LOGOUT_PATH = '/auth/logout'

/** Every key the shell or a plugin keeps starts with this ("alinha.", "alinha-registration-draft:", …). */
const KEY_PREFIX = 'alinha'

function clearKeys(storage: () => Storage): void {
  try {
    const s = storage()
    const keys = Array.from({ length: s.length }, (_, i) => s.key(i)).filter((k): k is string => !!k?.startsWith(KEY_PREFIX))
    keys.forEach((k) => s.removeItem(k))
  } catch {
    // Storage blocked (private window, policies): nothing was kept there.
  }
}

function xsrfToken(): string {
  const match = document.cookie.match(/(?:^|;\s*)XSRF-TOKEN=([^;]*)/)
  return match ? decodeURIComponent(match[1]) : ''
}

/**
 * Ends the session (alinha#221): each plugin forgets what it keeps in this browser, the shell forgets the login
 * attempt (so the redirect back from Keycloak is not taken for a login loop) and every `alinha*` key, then the
 * browser posts to the BFF's logout, which ends the Keycloak session and comes back to the home page.
 * A form post, not fetch: the answer is a redirect to Keycloak that the browser must follow as a page.
 *
 * Without the CSRF cookie the BFF would refuse the post and the person would stay signed in, so nothing is forgotten:
 * the page reloads instead, which brings a new cookie (or the login, if the session is gone) to try again.
 */
export function signOut(
  plugins: readonly FrontendPlugin[],
  submit: (form: HTMLFormElement) => void = (f) => f.submit(),
  reload: () => void = () => window.location.reload(),
): void {
  const token = xsrfToken()
  if (!token) {
    reload()
    return
  }
  for (const plugin of plugins) {
    try {
      plugin.onSignOut?.()
    } catch (e) {
      console.error(`Plugin ${plugin.id} failed to clean up on sign-out`, e)
    }
  }
  login.reset()
  reauthentication.forget()
  clearKeys(() => window.sessionStorage)
  clearKeys(() => window.localStorage)

  const form = document.createElement('form')
  form.method = 'POST'
  form.action = LOGOUT_PATH
  const csrf = document.createElement('input')
  csrf.type = 'hidden'
  csrf.name = '_csrf'
  csrf.value = token
  form.append(csrf)
  document.body.append(form)
  submit(form)
}
