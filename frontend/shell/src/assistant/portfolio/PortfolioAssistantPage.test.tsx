import { describe, expect, it } from 'vitest'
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

describe('PortfolioAssistantPage', () => {
  it('shows a conversation with its AI label and sources, and says it only reads', async () => {
    const api = fakeApi({ [BASE]: { conversations: [conversation()] } })
    renderWithHost(page, { url: '/portfolio/assistant', host: host(api) })

    expect(await screen.findByText(/só consulta/)).toBeInTheDocument()
    expect(await screen.findByRole('link', { name: /Quem está em risco/ })).toHaveAttribute('href', '/portfolio/assistant/c1')
  })

  it('opens the chosen conversation', async () => {
    const api = fakeApi({ [BASE]: { conversations: [conversation()] } })
    renderWithHost(page, { url: '/portfolio/assistant/c1', host: host(api) })

    expect(await screen.findByText('A Acme tem 2 conversas à espera.')).toBeInTheDocument()
    expect(screen.getByText('Gerado por IA. Confirme antes de agir.')).toBeInTheDocument()
    expect(within(screen.getByRole('list', { name: 'Fontes' })).getByText('Resumo dos clientes')).toBeInTheDocument()
  })

  it('creates a conversation and asks, without any tenant header or action card', async () => {
    const api = fakeApi({
      [`POST ${BASE}`]: { id: 'c9', topic: null, updatedAt: '2026-12-12T10:00:00Z', messages: [] },
      [`POST ${BASE}/c9/messages`]: conversation({ id: 'c9' }),
      [BASE]: { conversations: [] },
    })
    renderWithHost(page, { url: '/portfolio/assistant', host: host(api) })

    fireEvent.change(await screen.findByLabelText('A sua pergunta'), { target: { value: 'Quem está em risco?' } })
    fireEvent.click(screen.getByRole('button', { name: 'Perguntar' }))

    await waitFor(() => expect(api).toHaveBeenCalledWith(`${BASE}/c9/messages`, expect.objectContaining({ method: 'POST' })))
    for (const [, init] of (api as unknown as { mock: { calls: [string, RequestInit?][] } }).mock.calls) {
      expect(init?.headers ?? {}).not.toHaveProperty('X-Alinha-Tenant')
    }
    expect(screen.queryByRole('button', { name: /Confirmar/ })).not.toBeInTheDocument()
  })
})
