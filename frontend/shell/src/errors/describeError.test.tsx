import { ApiError, ERROR_MESSAGES, NetworkError } from '@alinha/plugin-sdk'
import { ErrorState } from '@alinha/ui'
import { QueryClient } from '@tanstack/react-query'
import { fireEvent, render, screen } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { AppProviders } from '../AppProviders'
import { login } from '../session/login'
import { describeError } from './describeError'

afterEach(() => vi.unstubAllGlobals())

describe('describeError', () => {
  it('blames the connection only for a network failure, and offers a retry', () => {
    expect(describeError(new NetworkError('/assets'))).toMatchObject({
      title: 'Não conseguimos carregar estes dados',
      message: ERROR_MESSAGES.network,
      canRetry: true,
      technicalDetail: undefined,
    })
  })

  it('says the server\'s own message, never the technical one (alinha#219)', () => {
    const error = new ApiError(503, '/assets', undefined, { code: 'IDENTITY_UNAVAILABLE', detail: 'Tente dentro de minutos.' })
    expect(describeError(error)).toMatchObject({ message: 'Tente dentro de minutos.', technicalDetail: undefined })
  })

  it('a permission refusal says there is no permission, without a retry', () => {
    expect(describeError(new ApiError(403, '/risks'))).toMatchObject({
      title: 'Não tem permissão para ver estes dados',
      message: ERROR_MESSAGES.forbidden,
      canRetry: false,
      action: undefined,
    })
  })

  it('a 403 that is not a refusal keeps the generic title and offers a reload, not a retry', () => {
    expect(describeError(new ApiError(403, '/risks', undefined, undefined, { hasForeignBody: true }))).toMatchObject({
      title: 'Não conseguimos carregar estes dados',
      message: ERROR_MESSAGES.refused,
      canRetry: false,
      action: { label: 'Atualizar a página' },
    })
  })

  it('a 429 says how long to wait', () => {
    const error = new ApiError(429, '/risks', undefined, undefined, { retryAfter: 30 })
    expect(describeError(error).message).toContain('Tente de novo dentro de 30 segundos.')
  })

  it('an unexpected error keeps its technical detail', () => {
    expect(describeError(new TypeError('x is undefined'))).toMatchObject({
      message: ERROR_MESSAGES.unexpected,
      technicalDetail: 'x is undefined',
    })
  })
})

describe('ErrorState inside the app providers', () => {
  const show = (error: unknown) =>
    render(
      <AppProviders queryClient={new QueryClient()}>
        <ErrorState error={error} onRetry={() => {}} />
      </AppProviders>,
    )

  it('uses the shell\'s description', () => {
    show(new ApiError(403, '/risks'))
    expect(screen.getByRole('heading', { name: 'Não tem permissão para ver estes dados' })).toBeInTheDocument()
    expect(document.querySelector('.lucide-lock')).toBeInTheDocument()
    expect(document.querySelector('.lucide-cloud-off')).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Tentar de novo' })).not.toBeInTheDocument()
  })

  it('an ended session (401) offers the login, not a retry', () => {
    const go = vi.spyOn(login, 'go').mockImplementation(() => {})
    show(new ApiError(401, '/risks'))
    expect(screen.getByText(ERROR_MESSAGES.unauthenticated)).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Tentar de novo' })).not.toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: 'Entrar novamente' }))
    expect(go).toHaveBeenCalledOnce()
    go.mockRestore()
  })

  it('a stale page (CSRF) is reloaded, not retried', () => {
    const reload = vi.fn()
    vi.stubGlobal('location', { ...window.location, reload })
    const detail = 'A página está desatualizada. Recarregue a página e tente de novo.'
    show(new ApiError(403, '/risks', undefined, { code: 'CSRF_INVALID', detail }))
    expect(screen.getByText(detail)).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Tentar de novo' })).not.toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: 'Atualizar a página' }))
    expect(reload).toHaveBeenCalledOnce()
  })
})
