import { describe, expect, it, vi } from 'vitest'
import { screen, waitFor, within } from '@testing-library/react'
import { ApiError, type PluginHost } from '@alinha/plugin-sdk'
import { fakeApi, renderWithHost } from './test/renderWithHost'
import { HandoffInbox } from './HandoffInbox'
import { INBOX_POLL_MS } from './api'

const item = (o = {}) => ({
  conversationId: 'c1', organizationId: 'o1', organizationName: 'Componentes Águeda', reason: 'requested', handedOffAt: '2026-12-01T10:00:00Z', ...o,
})
const orgs = [{ id: 'o1', slug: 'acme', name: 'Componentes Águeda' }, { id: 'o2', slug: 'beta', name: 'Beta' }]
const host = (api: ReturnType<typeof fakeApi>, o: Partial<PluginHost> = {}): Partial<PluginHost> =>
  ({ tenantId: null, organization: null, organizations: orgs, can: () => true, api, ...o })

describe('HandoffInbox', () => {
  it('lists the waiting conversations and deep-links to the conversation page of the client', async () => {
    const api = fakeApi({ '/assistant/handoffs': [item(), item({ conversationId: 'c2', organizationId: 'o2', organizationName: 'Beta', reason: 'low_confidence' })] })
    renderWithHost(<HandoffInbox />, { url: '/portfolio', host: host(api) })

    const region = await screen.findByRole('region', { name: 'Conversas à espera da equipa' })
    const links = within(region).getAllByRole('link')
    expect(links).toHaveLength(2)
    expect(links[0]).toHaveAttribute('href', '/portfolio/acme/assistant/c1')
    expect(links[1]).toHaveAttribute('href', '/portfolio/beta/assistant/c2')
    expect(within(region).getByText(/Pediu para falar com a equipa/)).toBeInTheDocument()
    expect(within(region).getByText(/O assistente não tinha a certeza/)).toBeInTheDocument()
    expect(within(region).getByLabelText('2 conversas')).toBeInTheDocument()
  })

  it('sends no tenant, and shows no link for an organization it does not know', async () => {
    const api = fakeApi({ '/assistant/handoffs': [item({ organizationId: 'gone' })] })
    renderWithHost(<HandoffInbox />, { url: '/portfolio', host: host(api) })
    expect(await screen.findByText('Componentes Águeda')).toBeInTheDocument()
    expect(screen.queryByRole('link')).not.toBeInTheDocument()
    expect(api).toHaveBeenCalledWith('/assistant/handoffs', expect.not.objectContaining({ headers: expect.anything() }))
  })

  it('shows nothing when empty, on error, or without the review permission (and does not even ask)', async () => {
    const empty = fakeApi({ '/assistant/handoffs': [] })
    const a = renderWithHost(<HandoffInbox />, { host: host(empty) })
    await waitFor(() => expect(empty).toHaveBeenCalled())
    expect(screen.queryByRole('region')).not.toBeInTheDocument()
    a.unmount()

    const failing = fakeApi({ '/assistant/handoffs': new ApiError(500, 'x', undefined, { code: 'X', detail: 'x' }) })
    const b = renderWithHost(<HandoffInbox />, { host: host(failing) })
    await waitFor(() => expect(failing).toHaveBeenCalled())
    expect(screen.queryByRole('region')).not.toBeInTheDocument()
    b.unmount()

    const denied = fakeApi({ '/assistant/handoffs': [item()] })
    renderWithHost(<HandoffInbox />, { host: host(denied, { can: () => false }) })
    expect(screen.queryByRole('region')).not.toBeInTheDocument()
    expect(denied).not.toHaveBeenCalled()
  })

  it('polls modestly', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true })
    try {
      const api = fakeApi({ '/assistant/handoffs': [item()] })
      renderWithHost(<HandoffInbox />, { host: host(api) })
      await screen.findByRole('region', { name: 'Conversas à espera da equipa' })
      expect(api).toHaveBeenCalledTimes(1)
      await vi.advanceTimersByTimeAsync(INBOX_POLL_MS + 100)
      await waitFor(() => expect(api).toHaveBeenCalledTimes(2))
    } finally {
      vi.useRealTimers()
    }
  })
})
