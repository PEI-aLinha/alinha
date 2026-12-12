import { afterEach, describe, expect, it, vi } from 'vitest'
import { cleanup, renderHook } from '@testing-library/react'
import type { ReactNode } from 'react'
import { ApiError, PluginHostContext, type PluginHost } from './index'
import { useAskAssistant } from './assistant'

afterEach(cleanup)

const CONVERSATION = '11111111-1111-4111-8111-111111111111'

const message = (role: string, over: Record<string, unknown> = {}) => ({
  id: crypto.randomUUID(), role, text: 'texto', sources: [], organizationSources: [], aiGenerated: true, notAnswered: false,
  heldForReview: false, edited: false, answerKind: 'organization', handoffSuggested: false, proposedActions: [], createdAt: '2026-12-14T10:00:00Z', ...over,
})

function setup(reply: unknown, failOn?: string) {
  const calls: Array<[string, RequestInit | undefined]> = []
  const api = vi.fn(async (path: string, init?: RequestInit) => {
    calls.push([path, init])
    if (failOn && path.endsWith(failOn)) throw new ApiError(503, path)
    if (path === '/assistant/conversations' && init?.method === 'POST') return { id: CONVERSATION }
    if (path.endsWith('/messages')) return reply
    return undefined
  }) as unknown as PluginHost['api']
  const host = { tenantId: 't1', organization: null, user: null, can: () => true, api, reauthenticate: async () => {} } as PluginHost
  const wrapper = ({ children }: { children: ReactNode }) => <PluginHostContext.Provider value={host}>{children}</PluginHostContext.Provider>
  return { wrapper, calls }
}

describe('useAskAssistant', () => {
  it('asks in a new conversation, returns the assistant\'s reply and deletes the conversation', async () => {
    const { wrapper, calls } = setup({ id: CONVERSATION, messages: [message('user'), message('assistant', { text: 'Comece pelas verificações.', sources: ['NIS2 art. 21'] })] })
    const { result } = renderHook(() => useAskAssistant(), { wrapper })

    const reply = await result.current('Resume o estado.')

    expect(reply.text).toBe('Comece pelas verificações.')
    expect(reply.sources).toEqual(['NIS2 art. 21'])
    expect(reply.notAnswered).toBe(false)
    expect(calls.map(([path, init]) => `${init?.method ?? 'GET'} ${path}`)).toEqual([
      'POST /assistant/conversations',
      `POST /assistant/conversations/${CONVERSATION}/messages`,
      `DELETE /assistant/conversations/${CONVERSATION}`,
    ])
    expect(JSON.parse(String(calls[1][1]?.body))).toEqual({ text: 'Resume o estado.' })
  })

  it('leaves out the [org:section] marks: the sources already list them', async () => {
    const { wrapper } = setup({ id: CONVERSATION, messages: [message('assistant', { text: 'Há 72 lacunas [org:get-audit-readiness].\n2. Corrigir [org:risks] primeiro.' })] })
    const { result } = renderHook(() => useAskAssistant(), { wrapper })

    const reply = await result.current('Resume.')

    expect(reply.text).toBe('Há 72 lacunas.\n2. Corrigir primeiro.')
  })

  it('leaves out a bracketed citation that repeats one of the listed sources, and keeps other brackets', async () => {
    const { wrapper } = setup({ id: CONVERSATION, messages: [message('assistant', {
      text: 'Use MFA [Regulamento 756/2026, anexo IV, O.PSF]. Marque [x] quando fizer.', sources: ['Regulamento 756/2026, anexo IV, O.PSF'],
    })] })
    const { result } = renderHook(() => useAskAssistant(), { wrapper })

    expect((await result.current('Resume.')).text).toBe('Use MFA. Marque [x] quando fizer.')
  })

  it('also leaves out a mark that names several sections', async () => {
    const { wrapper } = setup({ id: CONVERSATION, messages: [message('assistant', { text: 'Em atraso [org:list-my-tasks; org:get-roadmap]. Fim [org:risks;org:assessment].' })] })
    const { result } = renderHook(() => useAskAssistant(), { wrapper })

    expect((await result.current('Resume.')).text).toBe('Em atraso. Fim.')
  })

  it('names the organization data the reply used among its sources', async () => {
    const { wrapper } = setup({ id: CONVERSATION, messages: [message('assistant', { organizationSources: [{ id: 'assets', label: 'Ativos' }] })] })
    const { result } = renderHook(() => useAskAssistant(), { wrapper })

    expect((await result.current('q')).sources).toEqual(['Dados da organização: Ativos'])
  })

  it('reports not answered when the reply is held for review, is a notice or says it could not answer', async () => {
    for (const last of [message('notice'), message('assistant', { heldForReview: true }), message('assistant', { notAnswered: true })]) {
      const { wrapper } = setup({ id: CONVERSATION, messages: [last] })
      const { result } = renderHook(() => useAskAssistant(), { wrapper })

      expect((await result.current('q')).notAnswered).toBe(true)
    }
  })

  it('still deletes the conversation when sending fails, and shows the backend\'s message', async () => {
    const { wrapper, calls } = setup({}, '/messages')
    const { result } = renderHook(() => useAskAssistant(), { wrapper })

    await expect(result.current('q')).rejects.toThrow()
    expect(calls.some(([path, init]) => init?.method === 'DELETE' && path.endsWith(CONVERSATION))).toBe(true)
  })

  it('a failed delete never hides the answer', async () => {
    const { wrapper } = setup({ id: CONVERSATION, messages: [message('assistant', { text: 'ok' })] }, `/${CONVERSATION}`)
    const { result } = renderHook(() => useAskAssistant(), { wrapper })

    expect((await result.current('q')).text).toBe('ok')
  })
})
