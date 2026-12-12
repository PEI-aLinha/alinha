import { afterEach, describe, expect, it, vi } from 'vitest'
import { fireEvent, screen, waitFor } from '@testing-library/react'
import { fakeApi, renderWithHost } from './test/renderWithHost'
import { BRIEFING_PATH, type ClientBriefing } from './briefing'
import { BriefingLayout } from './BriefingLayout'
import { ChatWidget } from './ChatWidget'

const LIST = '/assistant/conversations'
const BRIEFING: ClientBriefing = {
  organizationName: 'Componentes Águeda',
  generatedAt: '2026-12-01T10:30:00Z',
  sections: [{ id: 'assessment', title: 'Avaliação', status: 'attention', items: [{ label: 'Lacunas', value: '4', route: 'assessment' }] }],
  nextActions: [],
}
const routes = { [`GET ${LIST}`]: { consultantEmail: null, conversations: [] }, [`GET ${BRIEFING_PATH}`]: BRIEFING }
const reviewer = (resource: string, action?: string) => resource === 'conversation' && action === 'review'

function renderWidget(url: string, can: (r: string, a?: string) => boolean = reviewer) {
  const api = fakeApi(routes)
  renderWithHost(<ChatWidget open onOpenChange={() => undefined} />, { url, host: { api, can } })
  return api
}

afterEach(() => vi.unstubAllGlobals())

describe('the briefing in the chat widget', () => {
  it('shows the collapsed strip to a consultant inside a client', async () => {
    renderWidget('/portfolio/acme/risks')
    const toggle = await screen.findByRole('button', { name: /Contexto do cliente: Componentes Águeda/ })
    expect(toggle).toHaveAttribute('aria-expanded', 'false')
    await waitFor(() => expect(toggle).toHaveTextContent('1 para ver'))
  })

  it('does not show it, nor fetch it, to a client of the platform', async () => {
    const api = renderWidget('/org/acme/risks', () => false)
    await screen.findByText(/Olá! Sou o assistente/)
    expect(screen.queryByText(/Contexto do cliente/)).not.toBeInTheDocument()
    expect(api.mock.calls.some(([path]) => path === BRIEFING_PATH)).toBe(false)
  })

  it('does not show it to a consultant on the portfolio list', async () => {
    renderWidget('/portfolio')
    await screen.findByText(/Olá! Sou o assistente/)
    expect(screen.queryByText(/Contexto do cliente/)).not.toBeInTheDocument()
  })

  it('«Perguntar ao assistente» fills the composer, keeps what was typed, and sends nothing', async () => {
    const api = renderWidget('/portfolio/acme/risks')
    const input = await screen.findByRole('textbox', { name: 'A sua pergunta' })
    fireEvent.change(input, { target: { value: 'Antes:' } })
    fireEvent.click(await screen.findByRole('button', { name: /Contexto do cliente/ }))

    fireEvent.click(await screen.findByRole('button', { name: 'Perguntar ao assistente sobre Avaliação' }))

    expect(input).toHaveValue('Antes:\nExplica o ponto «Avaliação» deste cliente e o que devo fazer.')
    expect(input).toHaveFocus()
    expect(api.mock.calls.filter(([, init]) => init?.method === 'POST')).toHaveLength(0)
  })

  it('shows a column instead of the strip in the expanded assistant (the page) on a wide screen', async () => {
    vi.stubGlobal('matchMedia', (query: string) => ({ matches: true, media: query, addEventListener: () => undefined, removeEventListener: () => undefined }))
    renderWithHost(<BriefingLayout expanded><p>conversa</p></BriefingLayout>, { url: '/portfolio/acme/risks', host: { api: fakeApi(routes), can: reviewer } })

    expect(await screen.findByRole('complementary', { name: 'Contexto do cliente' })).toBeInTheDocument()
    expect(screen.getByText('conversa')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /Contexto do cliente:/ })).not.toBeInTheDocument()
  })
})
