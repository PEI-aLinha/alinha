import { afterEach, describe, expect, it, vi } from 'vitest'
import { cleanup, renderHook, waitFor } from '@testing-library/react'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import type { ReactNode } from 'react'
import { ApiError, PluginHostContext, type PluginHost } from './index'
import {
  MAX_SUBJECTS_PER_CALL,
  REMOVED_USER_NAME,
  SYSTEM_NAME,
  UNKNOWN_USER_NAME,
  useUserNames,
  type UserName,
} from './userNames'

afterEach(cleanup)

const ANA = '8d0c1f4e-0000-4000-8000-000000000001'
const GONE = '8d0c1f4e-0000-4000-8000-000000000002'

function setup(api: PluginHost['api']) {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const host: PluginHost = { tenantId: 't1', organization: null, user: null, can: () => true, api, reauthenticate: async () => {} }
  const wrapper = ({ children }: { children: ReactNode }) => (
    <QueryClientProvider client={queryClient}>
      <PluginHostContext.Provider value={host}>{children}</PluginHostContext.Provider>
    </QueryClientProvider>
  )
  return { wrapper }
}

/** Answers like the backend: Ana is a person, anyone else was removed. */
function backend() {
  return vi.fn(async (_path: string, init?: RequestInit) => {
    const { subjects } = JSON.parse(String(init?.body)) as { subjects: string[] }
    const names: Record<string, UserName> = {}
    for (const subject of subjects) {
      names[subject] = subject === ANA ? { name: 'Ana Silva', kind: 'person' } : { name: REMOVED_USER_NAME, kind: 'removed' }
    }
    return { names }
  })
}

describe('useUserNames', () => {
  it('asks once for each distinct person and shows their names', async () => {
    const api = backend()
    const { wrapper } = setup(api as PluginHost['api'])
    const { result } = renderHook(() => useUserNames([ANA, GONE, ANA, 'system', null, undefined, '']), { wrapper })

    await waitFor(() => expect(result.current.isLoading).toBe(false))
    expect(api).toHaveBeenCalledTimes(1)
    expect(api).toHaveBeenCalledWith('/users/names', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ subjects: [ANA, GONE].sort() }),
      signal: expect.any(AbortSignal),
    })
    expect(result.current.nameOf(ANA)).toBe('Ana Silva')
    expect(result.current.nameOf(GONE)).toBe(REMOVED_USER_NAME)
    expect(result.current.names[ANA]).toEqual({ name: 'Ana Silva', kind: 'person' })
  })

  it('shows system as Sistema without asking', () => {
    const api = vi.fn()
    const { wrapper } = setup(api as PluginHost['api'])
    const { result } = renderHook(() => useUserNames(['system']), { wrapper })

    expect(result.current.nameOf('system')).toBe(SYSTEM_NAME)
    expect(result.current.isLoading).toBe(false)
    expect(api).not.toHaveBeenCalled()
  })

  it('asks nothing when there is nobody to name', () => {
    const api = vi.fn()
    const { wrapper } = setup(api as PluginHost['api'])
    renderHook(() => useUserNames([]), { wrapper })

    expect(api).not.toHaveBeenCalled()
  })

  it('splits a long list into calls the backend accepts', async () => {
    const api = backend()
    const { wrapper } = setup(api as PluginHost['api'])
    const subjects = Array.from({ length: MAX_SUBJECTS_PER_CALL + 1 }, (_, i) => `s${String(i).padStart(3, '0')}`)
    const { result } = renderHook(() => useUserNames([...subjects, ANA]), { wrapper })

    await waitFor(() => expect(result.current.isLoading).toBe(false))
    expect(api).toHaveBeenCalledTimes(2)
    for (const [, init] of api.mock.calls) {
      expect(JSON.parse(String(init?.body)).subjects.length).toBeLessThanOrEqual(MAX_SUBJECTS_PER_CALL)
    }
    expect(result.current.nameOf(ANA)).toBe('Ana Silva')
    expect(result.current.nameOf('s100')).toBe(REMOVED_USER_NAME)
  })

  it('still renders a label, never the id, when the identity provider is down', async () => {
    const api = vi.fn().mockRejectedValue(new ApiError(503, '/users/names', undefined, { code: 'IDENTITY_UNAVAILABLE' }))
    const { wrapper } = setup(api as PluginHost['api'])
    const { result } = renderHook(() => useUserNames([ANA, 'system']), { wrapper })

    await waitFor(() => expect(result.current.isError).toBe(true))
    expect(result.current.error).toBeInstanceOf(ApiError)
    expect(result.current.nameOf(ANA)).toBe(UNKNOWN_USER_NAME)
    expect(result.current.nameOf('system')).toBe(SYSTEM_NAME)
  })

  it('shows a label while loading and for a subject it was not asked about', async () => {
    const api = backend()
    const { wrapper } = setup(api as PluginHost['api'])
    const { result } = renderHook(() => useUserNames([ANA]), { wrapper })

    expect(result.current.nameOf(ANA)).toBe(UNKNOWN_USER_NAME)
    await waitFor(() => expect(result.current.nameOf(ANA)).toBe('Ana Silva'))
    expect(result.current.nameOf(GONE)).toBe(UNKNOWN_USER_NAME)
    expect(result.current.nameOf(null)).toBe(UNKNOWN_USER_NAME)
  })
})
