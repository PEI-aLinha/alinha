import { afterEach, describe, expect, it, vi } from 'vitest'
import { act, fireEvent, screen, waitFor, within } from '@testing-library/react'
import type { Role } from '@alinha/api-client'
import type { FrontendPlugin } from '@alinha/plugin-sdk'
import { json, meFor, renderApp } from '../test-utils'
import type { Conversation, Message } from './api'

afterEach(() => vi.unstubAllGlobals())

const BASE = '/api/assistant/conversations'
const NOW = '2026-12-01T10:00:00Z'
const PERMISSIONS = ['plugins:read', 'session:read', 'conversation:read', 'conversation:write']

const message = (o: Partial<Message> = {}): Message => ({
  id: 'm1', role: 'user', text: 'Pergunta', sources: [], organizationSources: [], aiGenerated: false, notAnswered: false,
  heldForReview: false, edited: false, createdAt: NOW, ...o,
})
const conversation = (o: Partial<Conversation> = {}): Conversation => ({
  id: 'c1', kind: 'question', topic: 'Sobre a NIS2', status: 'open', mine: true, createdAt: NOW, updatedAt: NOW,
  messages: [message()], ...o,
})
const roadmap = conversation({ id: 'c2', topic: 'Roadmap', messages: [message({ id: 'm2', text: 'E o roadmap?' })] })

function Tasks() {
  return <h1>Tarefas</h1>
}
const tasksPlugin: FrontendPlugin = {
  id: 'tasks',
  name: 'Tasks',
  routes: { client: [{ path: 'tasks', Component: Tasks }] },
  nav: [{ area: 'client', path: 'tasks', label: 'Tarefas' }],
}

interface Options {
  url: string
  role?: Role
  permissions?: string[]
  /** The server's conversations; creating and deleting change them. */
  conversations?: readonly Conversation[]
}

function render({ url, role = 'responsible', permissions = PERMISSIONS, conversations = [conversation(), roadmap] }: Options) {
  let stored = conversations
  // Resolved once the fake server has answered a question: a test waits for that, not for a guess of how long it takes.
  let markAnswered = () => {}
  const answeredByServer = new Promise<void>((resolve) => { markAnswered = resolve })
  const view = renderApp({
    url,
    plugins: [tasksPlugin],
    me: meFor(role, { permissions }),
    api: async (path, init) => {
      const method = init.method ?? 'GET'
      if (path === BASE && method === 'GET') return json({ consultantEmail: 'ana@consultora.pt', conversations: stored })
      if (path === BASE && method === 'POST') {
        const created = conversation({ id: 'c9', topic: null, messages: [] })
        stored = [created, ...stored]
        return json(created, 201)
      }
      if (path === `${BASE}/c9/messages`) {
        const answered = conversation({
          id: 'c9', topic: 'Nova pergunta',
          messages: [message({ text: 'Olá' }), message({ id: 'a', role: 'assistant', text: 'Bom dia.', aiGenerated: true })],
        })
        stored = stored.map((c) => (c.id === 'c9' ? answered : c))
        markAnswered()
        return json(answered)
      }
      if ([`${BASE}/c1`, `${BASE}/c9`].includes(path) && method === 'DELETE') {
        stored = stored.filter((c) => `${BASE}/${c.id}` !== path)
        return new Response(null, { status: 204 })
      }
      return json({}, 404)
    },
  })
  return { ...view, answeredByServer }
}

const title = () => screen.findByRole('heading', { level: 1, name: 'Assistente' })
const log = () => screen.getByRole('log', { name: 'Mensagens' })
/** Opens «Histórico», the list of conversations. */
async function openHistory() {
  await screen.findByRole('log', { name: 'Mensagens' }) // the composer takes the focus when the thread appears
  fireEvent.click(await screen.findByRole('button', { name: 'Histórico' }))
  return screen.findByRole('dialog', { name: 'Histórico de conversas' })
}
const entry = (history: HTMLElement, name: RegExp) => within(history).getByRole('button', { name })
const composer = () => screen.getByRole('textbox', { name: 'A sua pergunta' })
const listGets = (calls: { url: string; init: RequestInit }[]) =>
  calls.filter((c) => c.url === BASE && (c.init.method ?? 'GET') === 'GET').length

describe('AssistantPage', () => {
  it('is the chat itself: a hidden title, two buttons, a greeting and the suggestions, without the floating widget', async () => {
    render({ url: '/org/acme/assistant' })

    expect(await title()).toHaveClass('sr-only')
    expect(await screen.findByRole('heading', { name: 'Olá, Rui. Em que posso ajudar?' })).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Histórico' })).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Nova conversa' })).toBeInTheDocument()
    for (const name of ['O que me falta fazer?', 'Redigir uma política', 'Em que ponto está a avaliação?', 'O que é a NIS2?']) {
      expect(screen.getByRole('button', { name })).toBeInTheDocument()
    }
    expect(composer()).toBeInTheDocument()
    expect(screen.getByText(/Respostas geradas por IA, podem ter erros\./)).toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Falar com a equipa de consultoria' })).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Assistente IA' })).not.toBeInTheDocument()
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
    const menu = screen.getByRole('navigation', { name: 'Navegação principal' })
    expect(within(menu).getByRole('link', { name: 'Assistente' })).toHaveAttribute('aria-current', 'page')
  })

  it('offers the suggestions behind «+» too, and sends the one chosen', async () => {
    const { calls } = render({ url: '/org/acme/assistant/c1' })
    await within(await screen.findByRole('log', { name: 'Mensagens' })).findByText('Pergunta')

    fireEvent.click(screen.getByRole('button', { name: 'Sugestões' }))
    const menu = await screen.findByRole('dialog', { name: 'Sugestões' })
    fireEvent.click(within(menu).getByRole('button', { name: 'O que é a NIS2?' }))

    await waitFor(() => expect(calls.some((c) => c.url.startsWith(`${BASE}/c1/messages`))).toBe(true))
    expect(screen.queryByRole('dialog', { name: 'Sugestões' })).not.toBeInTheDocument()
  })

  it('opens the conversation named in the address, and the history changes the address', async () => {
    const { router } = render({ url: '/org/acme/assistant/c2' })

    await title()
    expect(await within(await screen.findByRole('log', { name: 'Mensagens' })).findByText('E o roadmap?')).toBeInTheDocument()

    const history = await openHistory()
    expect(entry(history, /^Roadmap/)).toHaveAttribute('aria-current', 'true')
    fireEvent.click(entry(history, /^Sobre a NIS2/))
    await waitFor(() => expect(router.state.location.pathname).toBe('/org/acme/assistant/c1'))
    expect(screen.queryByRole('dialog', { name: 'Histórico de conversas' })).not.toBeInTheDocument()
    expect(within(log()).getByText('Pergunta')).toBeInTheDocument()
    await waitFor(() => expect(composer()).toHaveFocus())

    fireEvent.click(screen.getByRole('button', { name: 'Nova conversa' }))
    await waitFor(() => expect(router.state.location.pathname).toBe('/org/acme/assistant'))
    expect(within(log()).queryByText('Pergunta')).not.toBeInTheDocument()
  })

  it('creates the conversation on the first question, replaces the address and sends no page route', async () => {
    const { router, calls, answeredByServer } = render({ url: '/org/acme/assistant' })
    await title()
    fireEvent.change(await screen.findByRole('textbox', { name: 'A sua pergunta' }), { target: { value: 'Olá' } })
    fireEvent.click(screen.getByRole('button', { name: 'Enviar mensagem' }))
    await act(() => answeredByServer)

    expect(await screen.findByText('Bom dia.')).toBeInTheDocument()
    expect(router.state.location.pathname).toBe('/org/acme/assistant/c9')
    expect(router.state.historyAction).toBe('REPLACE')
    const sent = calls.find((c) => c.url === `${BASE}/c9/messages`)!
    expect(JSON.parse(sent.init.body as string)).toEqual({ text: 'Olá' })
    expect(screen.queryByText('Esta conversa já não existe.')).not.toBeInTheDocument()
  })

  it('says an unknown conversation no longer exists, after asking again, and goes back to the new one', async () => {
    const { router, calls } = render({ url: '/org/acme/assistant/gone' })

    expect(await screen.findByText('Esta conversa já não existe.')).toBeInTheDocument()
    await waitFor(() => expect(router.state.location.pathname).toBe('/org/acme/assistant'))
    expect(router.state.historyAction).toBe('REPLACE')
    expect(listGets(calls)).toBeGreaterThan(0)
    expect(await screen.findByRole('button', { name: 'O que é a NIS2?' })).toBeInTheDocument()
  })

  it('goes back to the new conversation after deleting the open one, without saying it is gone', async () => {
    const { router } = render({ url: '/org/acme/assistant/c1' })
    await title()
    const history = await openHistory()
    fireEvent.click(await within(history).findByRole('button', { name: 'Apagar a conversa Sobre a NIS2' }))
    fireEvent.click(within(history).getByRole('button', { name: 'Confirmar apagar' }))

    await waitFor(() => expect(router.state.location.pathname).toBe('/org/acme/assistant'))
    expect(screen.queryByText('Esta conversa já não existe.')).not.toBeInTheDocument()
  })

  it.each([
    ['deleted after being opened by its address', '/org/acme/assistant/c1'],
    ['deleted after being created here', '/org/acme/assistant'],
  ])('says a conversation %s no longer exists when its address is opened again', async (_, url) => {
    const { router, answeredByServer } = render({ url })
    await title()
    let id = 'c1'
    let topic = 'Sobre a NIS2'
    if (!url.endsWith('c1')) {
      fireEvent.change(await screen.findByRole('textbox', { name: 'A sua pergunta' }), { target: { value: 'Olá' } })
      fireEvent.click(screen.getByRole('button', { name: 'Enviar mensagem' }))
      await act(() => answeredByServer)
      await screen.findByText('Bom dia.')
      id = 'c9'
      topic = 'Nova pergunta'
    }
    const history = await openHistory()
    fireEvent.click(await within(history).findByRole('button', { name: `Apagar a conversa ${topic}` }))
    fireEvent.click(within(history).getByRole('button', { name: 'Confirmar apagar' }))
    await waitFor(() => expect(router.state.location.pathname).toBe('/org/acme/assistant'))
    // The router's location changes before React renders it, and nothing on screen tells the two apart: going there
    // inside act() makes sure the new conversation was rendered before leaving it again.
    await act(() => router.navigate('/org/acme/assistant'))

    await act(() => router.navigate(`/org/acme/assistant/${id}`))

    expect(await screen.findByText('Esta conversa já não existe.')).toBeInTheDocument()
    await waitFor(() => expect(router.state.location.pathname).toBe('/org/acme/assistant'))
  })

  it('moves focus to the title, not to the composer, when reached from another page', async () => {
    const { router } = render({ url: '/org/acme/tasks' })
    await screen.findByRole('heading', { name: 'Tarefas' })

    await act(() => router.navigate('/org/acme/assistant/c2'))

    await within(await screen.findByRole('log', { name: 'Mensagens' })).findByText('E o roadmap?')
    await waitFor(() => expect(screen.getByRole('heading', { level: 1, name: 'Assistente' })).toHaveFocus())
    expect(composer()).not.toHaveFocus()
    expect(document.title).toBe('Assistente · Acme, Lda. · aLinha')
  })

  it('brings the floating widget back on the other pages', async () => {
    const { router } = render({ url: '/org/acme/assistant' })
    await title()

    await act(() => router.navigate('/org/acme/tasks'))

    await screen.findByRole('heading', { name: 'Tarefas' })
    expect(screen.getAllByRole('button', { name: 'Assistente IA' })).toHaveLength(2)
  })

  it.each([
    ['/org/acme?chat=c2', 'responsible', '/org/acme/assistant/c2'],
    ['/portfolio/acme?chat=c2', 'consultant', '/portfolio/acme/assistant/c2'],
    ['/org/acme?chat=c2', 'consultant', '/portfolio/acme/assistant/c2'],
  ] as const)('opens the deep link %s of a %s on the page', async (url, role, expected) => {
    const { router } = render({ url, role })

    await waitFor(() => expect(router.state.location.pathname).toBe(expected))
    expect(await within(await screen.findByRole('log', { name: 'Mensagens' })).findByText('E o roadmap?')).toBeInTheDocument()
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
  })

  it('without conversation:read there is no menu entry, no page and no redirect', async () => {
    const permissions = ['plugins:read', 'session:read']
    const { router, calls } = render({ url: '/org/acme/assistant', permissions })

    expect(await screen.findByRole('heading', { level: 1, name: 'Não tem acesso a esta página' })).toBeInTheDocument()
    expect(screen.queryByRole('link', { name: 'Assistente' })).not.toBeInTheDocument()
    expect(listGets(calls)).toBe(0)

    await act(() => router.navigate('/org/acme?chat=c2'))
    await waitFor(() => expect(router.state.location.pathname).toBe('/org/acme/tasks'))
  })
})
