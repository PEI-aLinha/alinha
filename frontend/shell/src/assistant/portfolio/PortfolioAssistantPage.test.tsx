import { afterEach, describe, expect, it, vi } from 'vitest'
import { fireEvent, screen, waitFor, within } from '@testing-library/react'
import { Route, Routes } from 'react-router'
import { fakeApi, renderWithHost } from '../test/renderWithHost'
import { PortfolioAssistantPage } from './PortfolioAssistantPage'

const BASE = '/assistant/portfolio/conversations'
const conversation = (o = {}) => ({
  id: 'c1', topic: 'Quem está em risco?', updatedAt: '2026-12-12T10:00:00Z',
  messages: [
    { id: 'm1', role: 'user', text: 'Quem está em risco?', sources: [], notAnswered: false, aiGenerated: false, createdAt: '2026-12-12T10:00:00Z' },
    { id: 'm2', role: 'assistant', text: 'A Acme tem 2 conversas à espera.', sources: [{ id: 'org:clients-summary', kind: 'organization', label: 'Resumo dos clientes' }], notAnswered: false, aiGenerated: true, createdAt: '2026-12-12T10:00:01Z' },
  ],
  ...o,
})
const page = (
  <Routes><Route path="/portfolio/assistant/:conversationId?" element={<PortfolioAssistantPage />} /></Routes>
)
const host = (api: ReturnType<typeof fakeApi>) => ({ tenantId: null, organization: null, can: () => true, api })

const sse = (event: string, data: unknown) => `event: ${event}\ndata: ${JSON.stringify(data)}\n\n`

describe('PortfolioAssistantPage', () => {
  afterEach(() => vi.unstubAllGlobals())

  it('uses the same chat UI: history, new conversation, composer, suggestions and the action note', async () => {
    const api = fakeApi({ [BASE]: { conversations: [] } })
    renderWithHost(page, { url: '/portfolio/assistant', host: host(api) })

    expect(await screen.findByRole('heading', { level: 2, name: /Em que posso ajudar/ })).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Histórico' })).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Nova conversa' })).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Sugestões' })).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Enviar mensagem' })).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Que clientes têm conversas à espera?' })).toBeInTheDocument()
    expect(screen.getByText(/diga a empresa: o assistente prepara a proposta e você confirma/)).toBeInTheDocument()
    expect(screen.queryByText(/só consulta/)).not.toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Registar um ativo numa empresa' })).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /Falar com a equipa/ })).not.toBeInTheDocument()
  })

  it('lists the conversations in the history menu and deletes one after confirming', async () => {
    const api = fakeApi({ [BASE]: { conversations: [conversation()] }, [`DELETE ${BASE}/c1`]: undefined })
    renderWithHost(page, { url: '/portfolio/assistant/c1', host: host(api) })

    fireEvent.click(await screen.findByRole('button', { name: 'Histórico' }))
    expect(await screen.findByRole('button', { name: 'Quem está em risco?' })).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /Mudar o nome/ })).not.toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: /^Apagar a conversa/ }))
    fireEvent.click(screen.getByRole('button', { name: 'Confirmar apagar' }))
    await waitFor(() => expect(api).toHaveBeenCalledWith(`${BASE}/c1`, expect.objectContaining({ method: 'DELETE' })))
  })

  it('opens the chosen conversation with its AI reply and sources, and no rating', async () => {
    const api = fakeApi({ [BASE]: { conversations: [conversation()] } })
    renderWithHost(page, { url: '/portfolio/assistant/c1', host: host(api) })

    expect(await screen.findByText('A Acme tem 2 conversas à espera.')).toBeInTheDocument()
    expect(screen.getByText(/Respostas geradas por IA/)).toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: '1 fonte' }))
    expect(within(screen.getByRole('list', { name: 'Fontes da resposta' })).getByText(/Resumo dos clientes/)).toBeInTheDocument()
    expect(screen.queryByRole('group', { name: 'Avaliar esta resposta' })).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /Confirmar/ })).not.toBeInTheDocument()
  })

  it('creates a conversation and asks, without any tenant header', async () => {
    const api = fakeApi({
      [`POST ${BASE}`]: { id: 'c9', topic: null, updatedAt: '2026-12-12T10:00:00Z', messages: [] },
      [`POST ${BASE}/c9/messages`]: conversation({ id: 'c9' }),
      [BASE]: { conversations: [] },
    })
    renderWithHost(page, { url: '/portfolio/assistant', host: host(api) })

    fireEvent.change(await screen.findByLabelText('A sua pergunta'), { target: { value: 'Quem está em risco?' } })
    fireEvent.click(screen.getByRole('button', { name: 'Enviar mensagem' }))

    await waitFor(() => expect(api).toHaveBeenCalledWith(`${BASE}/c9/messages`, expect.objectContaining({ method: 'POST' })))
    for (const [, init] of (api as unknown as { mock: { calls: [string, RequestInit?][] } }).mock.calls) {
      expect(init?.headers ?? {}).not.toHaveProperty('X-Alinha-Tenant')
    }
  })

  it('streams the answer: the stream is used with no tenant header, and the plain endpoint is not', async () => {
    let finish!: () => void
    const encoder = new TextEncoder()
    const body = new ReadableStream<Uint8Array>({
      start: (controller) => {
        controller.enqueue(encoder.encode(sse('status', { stage: 'consulting', label: 'A ver os seus clientes…', step: 1 })))
        finish = () => {
          controller.enqueue(encoder.encode(sse('message', conversation({ id: 'c9' }))))
          controller.close()
        }
      },
    })
    const fetchFn = vi.fn(async () => new Response(body, { status: 200, headers: { 'Content-Type': 'text/event-stream' } }))
    vi.stubGlobal('fetch', fetchFn)
    const api = fakeApi({
      [`POST ${BASE}`]: { id: 'c9', topic: null, updatedAt: '2026-12-12T10:00:00Z', messages: [] },
      [BASE]: { conversations: [] },
    })
    renderWithHost(page, { url: '/portfolio/assistant', host: host(api) })

    fireEvent.change(await screen.findByLabelText('A sua pergunta'), { target: { value: 'Quem está em risco?' } })
    fireEvent.click(screen.getByRole('button', { name: 'Enviar mensagem' }))

    expect(await screen.findByText('A ver os seus clientes…')).toBeInTheDocument()
    finish()
    await waitFor(() => expect(screen.queryByText('A ver os seus clientes…')).not.toBeInTheDocument())
    const [url, init] = fetchFn.mock.calls[0] as unknown as [string, RequestInit]
    expect(url).toBe(`/api${BASE}/c9/messages/stream`)
    expect((init.headers as Headers).has('X-Alinha-Tenant')).toBe(false)
    expect(api).not.toHaveBeenCalledWith(`${BASE}/c9/messages`, expect.anything())
  })

  it('falls back to the plain endpoint when the stream is refused before any event', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response('', { status: 404 })))
    const api = fakeApi({
      [`POST ${BASE}`]: { id: 'c9', topic: null, updatedAt: '2026-12-12T10:00:00Z', messages: [] },
      [`POST ${BASE}/c9/messages`]: conversation({ id: 'c9' }),
      [BASE]: { conversations: [] },
    })
    renderWithHost(page, { url: '/portfolio/assistant', host: host(api) })

    fireEvent.change(await screen.findByLabelText('A sua pergunta'), { target: { value: 'Quem está em risco?' } })
    fireEvent.click(screen.getByRole('button', { name: 'Enviar mensagem' }))

    await waitFor(() => expect(api).toHaveBeenCalledWith(`${BASE}/c9/messages`, expect.objectContaining({ method: 'POST' })))
  })
})
