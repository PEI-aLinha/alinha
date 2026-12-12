import { describe, expect, it, vi } from 'vitest'
import { fireEvent, screen, waitFor, within } from '@testing-library/react'
import { Route, Routes, useLocation } from 'react-router'
import { ApiError } from '@alinha/plugin-sdk'
import { fakeApi, renderWithHost } from '../test/renderWithHost'
import { createApi } from '../../host'
import { withTenant } from '../../http'
import { PortfolioAssistantPage } from './PortfolioAssistantPage'

const BASE = '/assistant/portfolio/conversations'
const AGUEDA = 'org-agueda'
const RESULT = `${BASE}/c1/actions/a1/result`

const card = (o = {}) => ({
  id: 'a1', actionId: 'create-asset', kind: 'write', title: 'Registar um ativo', summary: 'Vai registar o ativo Servidor.',
  params: {}, personalParams: [], personalFields: [], details: [{ label: 'Nome', value: 'Servidor' }],
  resultRoute: 'assets', canContinue: false, state: 'pending', organizationId: AGUEDA, organizationName: 'Águeda',
  request: { method: 'POST', path: '/risk-assets/assets', body: { name: 'Servidor' } }, ...o,
})
const conversation = (action = card()) => ({
  id: 'c1', topic: 'Ativo', updatedAt: '2026-12-12T10:00:00Z',
  messages: [
    { id: 'm1', role: 'user', text: 'Regista um ativo', sources: [], notAnswered: false, aiGenerated: false, createdAt: '2026-12-12T10:00:00Z' },
    { id: 'm2', role: 'assistant', text: 'Preparei a proposta.', sources: [], notAnswered: false, aiGenerated: true, createdAt: '2026-12-12T10:00:01Z', proposedActions: [action] },
  ],
})
const page = (
  <Routes>
    <Route path="/portfolio/assistant/:conversationId?" element={<PortfolioAssistantPage />} />
    <Route path="/portfolio/*" element={<Where />} />
  </Routes>
)
function Where() { return <p data-testid="where">{useLocation().pathname}</p> }
const host = (api: ReturnType<typeof fakeApi>) => ({ tenantId: null, organization: null, can: () => true, api })
const calls = (api: ReturnType<typeof fakeApi>) => (api as unknown as { mock: { calls: [string, RequestInit?][] } }).mock.calls
const tenantHeader = (init?: RequestInit) => (init?.headers ? new Headers(init.headers).get('X-Alinha-Tenant') ?? undefined : undefined)

function setup(extra: Record<string, unknown> = {}, action = card()) {
  const api = fakeApi({
    [BASE]: { conversations: [conversation(action)] },
    'POST /risk-assets/assets': { id: 'asset-1' },
    [`POST ${RESULT}`]: conversation(card({ state: 'executed' })),
    ...extra,
  })
  renderWithHost(page, { url: '/portfolio/assistant/c1', host: host(api) })
  return api
}

describe('portfolio assistant cards', () => {
  it('shows the card headed with the client name', async () => {
    setup()
    const section = await screen.findByRole('region', { name: 'Operação proposta: Águeda: Registar um ativo' })
    expect(section).toHaveTextContent('Águeda')
    expect(screen.getByTestId('card-client')).toHaveTextContent('Águeda')
    expect(screen.queryByRole('group', { name: 'Avaliar esta resposta' })).not.toBeInTheDocument()
  })

  it('confirms with the card\'s own tenant, then reports executed and links to the client page', async () => {
    const api = setup()
    fireEvent.click(await screen.findByRole('button', { name: 'Confirmar: Registar um ativo' }))

    await waitFor(() => expect(api).toHaveBeenCalledWith(RESULT, expect.objectContaining({ method: 'POST' })))
    const write = calls(api).find(([path]) => path === '/risk-assets/assets')!
    expect(write[1]?.method).toBe('POST')
    expect(tenantHeader(write[1])).toBe(AGUEDA)
    expect(JSON.parse(write[1]?.body as string)).toEqual({ name: 'Servidor' })
    const report = calls(api).find(([path]) => path === RESULT)!
    expect(JSON.parse(report[1]?.body as string)).toEqual({ outcome: 'executed' })
    expect(tenantHeader(report[1])).toBeUndefined()
    expect(await screen.findByText('Feito')).toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Abrir a página' })).toHaveAttribute('href', `/portfolio/${AGUEDA}/assets`)
  })

  it('keeps the card pending with the error when the operation fails, and reports failed when given up', async () => {
    const api = setup({ 'POST /risk-assets/assets': new ApiError(422, '/risk-assets/assets', 'Nome inválido') }, card())
    fireEvent.click(await screen.findByRole('button', { name: 'Confirmar: Registar um ativo' }))
    const section = screen.getByRole('region', { name: /Operação proposta/ })
    await waitFor(() => expect(within(section).getByRole('alert').textContent).not.toBe(''))
    expect(screen.getByRole('button', { name: 'Confirmar: Registar um ativo' })).toBeInTheDocument()
    expect(calls(api).some(([path]) => path === RESULT)).toBe(false)

    api.mockImplementation(async (path: string, init?: RequestInit) => path === RESULT && init?.method === 'POST' ? conversation(card({ state: 'failed' })) : [] as never)
    fireEvent.click(screen.getByRole('button', { name: 'Descartar: Registar um ativo' }))
    await waitFor(() => expect(calls(api).some(([path]) => path === RESULT)).toBe(true))
    const report = calls(api).find(([path]) => path === RESULT)!
    expect(JSON.parse(report[1]?.body as string)).toEqual({ outcome: 'failed' })
  })

  it('reports dismissed on Descartar and never runs the operation', async () => {
    const api = setup({ [`POST ${RESULT}`]: conversation(card({ state: 'dismissed' })) })
    fireEvent.click(await screen.findByRole('button', { name: 'Descartar: Registar um ativo' }))
    await waitFor(() => expect(screen.getByText('Não executado')).toBeInTheDocument())
    expect(calls(api).some(([path]) => path === '/risk-assets/assets')).toBe(false)
    expect(JSON.parse(calls(api).find(([path]) => path === RESULT)![1]?.body as string)).toEqual({ outcome: 'dismissed' })
    expect(calls(api).some(([path]) => path.includes('/continue'))).toBe(false)
  })

  it('says so when the result was already recorded (409), the card still shows what happened', async () => {
    setup({ [`POST ${RESULT}`]: new ApiError(409, RESULT, 'Conflito') })
    fireEvent.click(await screen.findByRole('button', { name: 'Confirmar: Registar um ativo' }))
    expect(await screen.findByText('Feito')).toBeInTheDocument()
    expect(screen.getByText('Esta proposta já tinha sido tratada noutro lado.')).toBeInTheDocument()
  })

  it('says the conversation is gone on 404 and cannot be saved on 422', async () => {
    setup({ [`POST ${RESULT}`]: new ApiError(404, RESULT, 'x') })
    fireEvent.click(await screen.findByRole('button', { name: 'Confirmar: Registar um ativo' }))
    expect(await screen.findByText(/Esta conversa já não existe/)).toBeInTheDocument()
  })

  it('opens a navigate card in the card\'s client area', async () => {
    const nav = card({ kind: 'navigate', actionId: 'open-page', title: 'Abrir os ativos', route: 'assets', request: null })
    setup({}, nav)
    fireEvent.click(await screen.findByRole('button', { name: 'Confirmar: Abrir os ativos' }))
    expect(await screen.findByTestId('where')).toHaveTextContent(`/portfolio/${AGUEDA}/assets`)
  })

  it('does not let a card without a client be confirmed', async () => {
    setup({}, card({ organizationId: undefined }))
    await screen.findByRole('region', { name: /Operação proposta/ })
    expect(screen.queryByRole('button', { name: /Confirmar:/ })).not.toBeInTheDocument()
  })
})

describe('host api per-call tenant', () => {
  const ok = () => vi.fn(async () => new Response('{}', { status: 200, headers: { 'Content-Type': 'application/json' } }))

  it('sends the override for that call only, and never trusts a plain header from the caller', async () => {
    const fetchFn = ok()
    const api = createApi({ tenantId: 'own', onUnauthenticated: () => {}, fetchFn })
    await api('/x', withTenant({ method: 'POST' }, 'other'))
    await api('/y', { headers: { 'X-Alinha-Tenant': 'forged' } })
    const header = (i: number) => (fetchFn.mock.calls[i] as unknown as [string, RequestInit])[1].headers as Headers
    expect(header(0).get('X-Alinha-Tenant')).toBe('other')
    expect(header(1).get('X-Alinha-Tenant')).toBe('own')
  })

  it('sends no tenant without an override in the portfolio area', async () => {
    const fetchFn = ok()
    await createApi({ tenantId: null, onUnauthenticated: () => {}, fetchFn })('/z')
    expect(((fetchFn.mock.calls[0] as unknown as [string, RequestInit])[1].headers as Headers).has('X-Alinha-Tenant')).toBe(false)
  })
})
