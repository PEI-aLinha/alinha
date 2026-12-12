import { afterEach, describe, expect, it, vi } from 'vitest'
import { act, cleanup, renderHook } from '@testing-library/react'
import { MemoryRouter, useLocation } from 'react-router'
import type { ReactNode } from 'react'
import { ApiError, PluginHostContext, type PluginHost } from './index'
import { useAskAssistant, useContinueInChat, useDiscardConversation, useInlineAssistant } from './assistant'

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
  it('asks in a new conversation and returns the reply with the conversation it keeps', async () => {
    const { wrapper, calls } = setup({ id: CONVERSATION, messages: [message('user'), message('assistant', { text: 'Comece pelas verificações.', sources: ['NIS2 art. 21'] })] })
    const { result } = renderHook(() => useAskAssistant(), { wrapper })

    const reply = await result.current('Resume o estado.')

    expect(reply.text).toBe('Comece pelas verificações.')
    expect(reply.sources).toEqual(['NIS2 art. 21'])
    expect(reply.notAnswered).toBe(false)
    expect(reply.conversationId).toBe(CONVERSATION)
    expect(calls.map(([path, init]) => `${init?.method ?? 'GET'} ${path}`)).toEqual([
      'POST /assistant/conversations',
      `POST /assistant/conversations/${CONVERSATION}/messages`,
    ])
    expect(JSON.parse(String(calls[1][1]?.body))).toEqual({ text: 'Resume o estado.' })
  })

  it('a follow-up continues the same conversation instead of opening another', async () => {
    const { wrapper, calls } = setup({ id: CONVERSATION, messages: [message('assistant', { text: 'Segunda resposta.' })] })
    const { result } = renderHook(() => useAskAssistant(), { wrapper })

    const reply = await result.current('E depois?', CONVERSATION)

    expect(reply.text).toBe('Segunda resposta.')
    expect(calls.map(([path, init]) => `${init?.method ?? 'GET'} ${path}`)).toEqual([`POST /assistant/conversations/${CONVERSATION}/messages`])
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

  it('deletes the conversation it opened when sending fails, and shows the backend\'s message', async () => {
    const { wrapper, calls } = setup({}, '/messages')
    const { result } = renderHook(() => useAskAssistant(), { wrapper })

    await expect(result.current('q')).rejects.toThrow()
    expect(calls.some(([path, init]) => init?.method === 'DELETE' && path.endsWith(CONVERSATION))).toBe(true)
  })

  it('a failed follow-up keeps the conversation the person is reading', async () => {
    const { wrapper, calls } = setup({}, '/messages')
    const { result } = renderHook(() => useAskAssistant(), { wrapper })

    await expect(result.current('q', CONVERSATION)).rejects.toThrow()
    expect(calls.some(([, init]) => init?.method === 'DELETE')).toBe(false)
  })
})

describe('useDiscardConversation', () => {
  it('deletes the conversation, and a failed delete never throws', async () => {
    const { wrapper, calls } = setup({}, `/${CONVERSATION}`)
    const { result } = renderHook(() => useDiscardConversation(), { wrapper })

    await expect(result.current(CONVERSATION)).resolves.toBeUndefined()
    expect(calls).toEqual([[`/assistant/conversations/${CONVERSATION}`, { method: 'DELETE' }]])
  })
})

describe('useContinueInChat', () => {
  it('opens the chat on the conversation through ?chat=, keeping the page and its other parameters', () => {
    const wrapper = ({ children }: { children: ReactNode }) => <MemoryRouter initialEntries={['/org/acme/tasks?vista=calendario']}>{children}</MemoryRouter>
    const { result } = renderHook(() => ({ go: useContinueInChat(), location: useLocation() }), { wrapper })

    act(() => result.current.go(CONVERSATION))

    expect(result.current.location.pathname).toBe('/org/acme/tasks')
    expect(new URLSearchParams(result.current.location.search).get('chat')).toBe(CONVERSATION)
    expect(new URLSearchParams(result.current.location.search).get('vista')).toBe('calendario')
  })
})

describe('the portfolio assistant', () => {
  it('asks in the portfolio\'s conversations, not an organization\'s', async () => {
    const calls: string[] = []
    const api = vi.fn(async (path: string, init?: RequestInit) => {
      calls.push(`${init?.method ?? 'GET'} ${path}`)
      if (path === '/assistant/portfolio/conversations') return { id: CONVERSATION }
      return { id: CONVERSATION, messages: [message('assistant', { text: 'Acme: 3 por rever.' })] }
    }) as unknown as PluginHost['api']
    const host = { tenantId: null, organization: null, user: null, can: () => true, api, reauthenticate: async () => {} } as unknown as PluginHost
    const wrapper = ({ children }: { children: ReactNode }) => <MemoryRouter><PluginHostContext.Provider value={host}>{children}</PluginHostContext.Provider></MemoryRouter>
    const { result } = renderHook(() => ({ ask: useAskAssistant('portfolio'), discard: useDiscardConversation('portfolio'), go: useContinueInChat('portfolio'), location: useLocation() }), { wrapper })

    expect((await result.current.ask('Quem precisa de mim?')).text).toBe('Acme: 3 por rever.')
    await result.current.discard(CONVERSATION)
    act(() => result.current.go(CONVERSATION))

    expect(calls).toEqual([
      'POST /assistant/portfolio/conversations',
      `POST /assistant/portfolio/conversations/${CONVERSATION}/messages`,
      `DELETE /assistant/portfolio/conversations/${CONVERSATION}`,
    ])
    expect(result.current.location.pathname).toBe(`/portfolio/assistant/${CONVERSATION}`)
  })
})

describe('a portfolio reply', () => {
  it('is read although its messages have no organization sources and list sources as objects', async () => {
    const api = vi.fn(async (path: string, init?: RequestInit) => {
      if (init?.method === 'POST' && path.endsWith('/conversations')) return { id: CONVERSATION }
      const portfolioMessage: Record<string, unknown> = { ...message('assistant', { text: 'Acme primeiro. [Acme, Lda.]' }), sources: [{ id: 'c1', kind: 'client', label: 'Acme, Lda.' }] }
      delete portfolioMessage.organizationSources
      return { id: CONVERSATION, messages: [portfolioMessage] }
    }) as unknown as PluginHost['api']
    const host = { tenantId: null, organization: null, user: null, can: () => true, api, reauthenticate: async () => {} } as unknown as PluginHost
    const wrapper = ({ children }: { children: ReactNode }) => <MemoryRouter><PluginHostContext.Provider value={host}>{children}</PluginHostContext.Provider></MemoryRouter>
    const { result } = renderHook(() => useAskAssistant('portfolio'), { wrapper })

    const reply = await result.current('Quem primeiro?')
    expect(reply.text).toBe('Acme primeiro.')
    expect(reply.sources).toEqual(['Acme, Lda.'])
  })
})

describe('a client tenant from the portfolio', () => {
  const ACME = { id: 'tenant-acme', slug: 'acme', name: 'Acme' }
  function setupPortfolio() {
    const calls: Array<[string, RequestInit | undefined]> = []
    const api = vi.fn(async (path: string, init?: RequestInit) => {
      calls.push([path, init])
      if (path === '/assistant/conversations' && init?.method === 'POST') return { id: CONVERSATION }
      if (path.endsWith('/messages')) return { id: CONVERSATION, messages: [message('assistant', { text: 'Resumo.' })] }
      return undefined
    }) as unknown as PluginHost['api']
    const host = { tenantId: null, organization: null, organizations: [ACME], user: null, can: () => true, api, reauthenticate: async () => {} } as PluginHost
    const wrapper = ({ children }: { children: ReactNode }) => <PluginHostContext.Provider value={host}>{children}</PluginHostContext.Provider>
    return { wrapper, calls }
  }
  const tenantOf = (init?: RequestInit) => new Headers(init?.headers).get('X-Alinha-Tenant')

  it('asks and discards in the client conversation, with that tenant on every call', async () => {
    const { wrapper, calls } = setupPortfolio()
    const { result } = renderHook(() => ({ ask: useAskAssistant('organization', ACME.id), discard: useDiscardConversation('organization', ACME.id) }), { wrapper })

    const reply = await result.current.ask('Resume.')
    await result.current.discard(reply.conversationId)

    expect(reply.text).toBe('Resumo.')
    expect(calls.map(([path]) => path)).toEqual([
      '/assistant/conversations', `/assistant/conversations/${CONVERSATION}/messages`, `/assistant/conversations/${CONVERSATION}`,
    ])
    expect(calls.map(([, init]) => tenantOf(init))).toEqual([ACME.id, ACME.id, ACME.id])
  })

  it('refuses a tenant that is not one of the session organizations, before any request', async () => {
    const { wrapper, calls } = setupPortfolio()
    const { result } = renderHook(() => useAskAssistant('organization', 'someone-else'), { wrapper })

    await expect(result.current('Resume.')).rejects.toThrow('Esta organização não faz parte da sua carteira.')
    expect(calls).toEqual([])
  })

  it('sends no tenant when none is asked for', async () => {
    const { wrapper, calls } = setupPortfolio()
    const { result } = renderHook(() => useAskAssistant(), { wrapper })

    await result.current('Resume.')

    expect(calls.map(([, init]) => tenantOf(init))).toEqual([null, null])
  })

  it('has no way to continue in the chat for a client, but keeps it without a tenant', () => {
    const { wrapper } = setupPortfolio()
    const client = renderHook(() => useInlineAssistant('organization', ACME.id), { wrapper: ({ children }) => <MemoryRouter>{wrapper({ children })}</MemoryRouter> })
    const own = renderHook(() => useInlineAssistant(), { wrapper: ({ children }) => <MemoryRouter>{wrapper({ children })}</MemoryRouter> })

    expect(client.result.current).not.toHaveProperty('onContinue')
    expect(own.result.current).toHaveProperty('onContinue')
  })
})
