import { ApiError, NetworkError, errorMessage, isPermissionRefusal } from '@alinha/plugin-sdk'
import type { ErrorDescription } from '@alinha/ui'
import { login } from '../session/login'

const LOAD_FAILED = 'Não conseguimos carregar estes dados'
const NOT_ALLOWED = 'Não tem permissão para ver estes dados'

/**
 * What `ErrorState` says about an error from the host (alinha#219). The message is `errorMessage`'s, as everywhere
 * else. A permission refusal gets its own title and no retry; any other 403 (a stale page, a proxy's refusal) is
 * reloaded, not retried; an ended session (401) offers the login. Only an
 * unexpected error (a bug, not an HTTP answer) keeps its technical detail.
 */
export function describeError(error: unknown): ErrorDescription {
  const forbidden = isPermissionRefusal(error)
  // Only a fresh page (and CSRF token) can turn any other 403 into an answer.
  const needsReload = error instanceof ApiError && error.status === 403 && !forbidden
  const isBug = error instanceof Error && !(error instanceof ApiError) && !(error instanceof NetworkError)
  const signedOut = error instanceof ApiError && error.status === 401
  return {
    title: forbidden ? NOT_ALLOWED : LOAD_FAILED,
    message: errorMessage(error),
    isRefusal: forbidden,
    canRetry: !forbidden && !needsReload && !signedOut,
    action: needsReload ? { label: 'Atualizar a página', run: () => window.location.reload() }
      : signedOut ? { label: 'Entrar novamente', run: () => login.go() }
        : undefined,
    technicalDetail: isBug ? error.message : undefined,
  }
}
