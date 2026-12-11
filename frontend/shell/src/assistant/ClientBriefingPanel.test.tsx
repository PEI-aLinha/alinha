import { afterEach, describe, expect, it, vi } from 'vitest'
import { fireEvent, screen, waitFor, within } from '@testing-library/react'
import { ApiError } from '@alinha/plugin-sdk'
import { fakeApi, renderWithHost } from './test/renderWithHost'
import { BRIEFING_PATH, type ClientBriefing } from './briefing'
import { ClientBriefingPanel } from './ClientBriefingPanel'

const BRIEFING: ClientBriefing = {
  organizationName: 'Componentes Águeda',
  generatedAt: '2026-12-01T10:30:00Z',
  sections: [
    { id: 'assessment', title: 'Avaliação', status: 'attention', items: [{ label: 'Lacunas', value: '4', route: 'assessment' }, { label: 'Estado', value: 'Em curso' }] },
    { id: 'risks', title: 'Riscos', status: 'attention', items: [{ label: 'Riscos altos', value: '2', route: 'risks' }] },
    { id: 'assets', title: 'Ativos', status: 'ok', items: [{ label: 'Registados', value: '12', route: 'assets' }] },
    { id: 'roadmap', title: 'Roadmap', status: 'none', items: [] },
  ],
  nextActions: [{ label: 'Rever as lacunas', reason: 'Há 4 controlos sem evidência.', route: 'assessment' }],
}

const PORTFOLIO = '/portfolio/acme/dashboard'
const consultant = { can: (resource: string, action?: string) => resource === 'conversation' && action === 'review' }

function renderPanel(routes: Record<string, unknown>, options: { url?: string; can?: (r: string, a?: string) => boolean; onAsk?: (t: string) => void; variant?: 'strip' | 'column' } = {}) {
  const api = fakeApi(routes)
  const view = renderWithHost(
    <ClientBriefingPanel variant={options.variant ?? 'strip'} onAsk={options.onAsk} />,
    { url: options.url ?? PORTFOLIO, host: { api, can: options.can ?? consultant.can } },
  )
  return { api, ...view }
}

afterEach(() => vi.useRealTimers())

describe('ClientBriefingPanel visibility', () => {
  it('shows nothing and asks nothing to a person without conversation:review', async () => {
    const { api } = renderPanel({ [`GET ${BRIEFING_PATH}`]: BRIEFING }, { can: () => false })
    await new Promise((r) => setTimeout(r, 0))
    expect(screen.queryByText(/Contexto do cliente/)).not.toBeInTheDocument()
    expect(api).not.toHaveBeenCalled()
  })

  it('shows nothing in the client area, even to a consultant', async () => {
    const { api } = renderPanel({ [`GET ${BRIEFING_PATH}`]: BRIEFING }, { url: '/org/acme/dashboard' })
    await new Promise((r) => setTimeout(r, 0))
    expect(screen.queryByText(/Contexto do cliente/)).not.toBeInTheDocument()
    expect(api).not.toHaveBeenCalled()
  })

  it('shows nothing in the portfolio list, where no client is chosen', async () => {
    renderPanel({ [`GET ${BRIEFING_PATH}`]: BRIEFING }, { url: '/portfolio' })
    await new Promise((r) => setTimeout(r, 0))
    expect(screen.queryByText(/Contexto do cliente/)).not.toBeInTheDocument()
  })
})

describe('ClientBriefingPanel strip', () => {
  it('is collapsed by default and summarises what needs attention', async () => {
    renderPanel({ [`GET ${BRIEFING_PATH}`]: BRIEFING })
    const toggle = await screen.findByRole('button', { name: /Contexto do cliente: Componentes Águeda/ })
    expect(toggle).toHaveAttribute('aria-expanded', 'false')
    await waitFor(() => expect(toggle).toHaveTextContent('2 para ver'))
    expect(screen.queryByText('Lacunas')).not.toBeInTheDocument()
  })

  it('says «1 para ver» in the singular and «Sem alertas» when nothing needs attention', async () => {
    const one = { ...BRIEFING, sections: [BRIEFING.sections[0]!, BRIEFING.sections[2]!] }
    const { unmount } = renderPanel({ [`GET ${BRIEFING_PATH}`]: one })
    expect(await screen.findByRole('button', { name: /1 para ver/ })).toBeInTheDocument()
    unmount()
    renderPanel({ [`GET ${BRIEFING_PATH}`]: { ...BRIEFING, sections: [BRIEFING.sections[2]!] } })
    expect(await screen.findByRole('button', { name: /Sem alertas/ })).toBeInTheDocument()
  })

  it('expands to the sections, with a text marker for every status', async () => {
    renderPanel({ [`GET ${BRIEFING_PATH}`]: BRIEFING })
    fireEvent.click(await screen.findByRole('button', { name: /Contexto do cliente/ }))

    const assessment = screen.getByRole('region', { name: 'Avaliação' })
    expect(within(assessment).getByText('Atenção')).toBeInTheDocument()
    expect(within(screen.getByRole('region', { name: 'Ativos' })).getByText('Em ordem')).toBeInTheDocument()
    expect(within(screen.getByRole('region', { name: 'Roadmap' })).getByText('Sem dados')).toBeInTheDocument()
    expect(within(assessment).getByText('Lacunas').closest('dl')).not.toBeNull()
    expect(within(assessment).getByText('Em curso')).toBeInTheDocument()
  })

  it('links the items with a route to that page of the client, and leaves the others as text', async () => {
    renderPanel({ [`GET ${BRIEFING_PATH}`]: BRIEFING })
    fireEvent.click(await screen.findByRole('button', { name: /Contexto do cliente/ }))

    expect(screen.getByRole('link', { name: 'Riscos altos: 2' })).toHaveAttribute('href', '/portfolio/acme/risks')
    expect(screen.getByRole('link', { name: 'Lacunas: 4' })).toHaveAttribute('href', '/portfolio/acme/assessment')
    expect(screen.queryByRole('link', { name: /Estado/ })).not.toBeInTheDocument()
  })

  it('does not turn a route that leaves the client area into a link', async () => {
    const hostile = { ...BRIEFING, sections: [{ id: 'x', title: 'X', status: 'ok' as const, items: [{ label: 'Fora', value: '1', route: 'https://evil.example/x' }, { label: 'Cima', value: '2', route: '../../org' }] }], nextActions: [] }
    renderPanel({ [`GET ${BRIEFING_PATH}`]: hostile })
    fireEvent.click(await screen.findByRole('button', { name: /Contexto do cliente/ }))
    await screen.findByText('Fora')
    expect(screen.queryAllByRole('link')).toHaveLength(0)
  })

  it('lists «O que fazer a seguir» with the reason and a link', async () => {
    renderPanel({ [`GET ${BRIEFING_PATH}`]: BRIEFING })
    fireEvent.click(await screen.findByRole('button', { name: /Contexto do cliente/ }))

    const next = screen.getByRole('region', { name: 'O que fazer a seguir' })
    expect(within(next).getByRole('link', { name: 'Rever as lacunas' })).toHaveAttribute('href', '/portfolio/acme/assessment')
    expect(within(next).getByText('Há 4 controlos sem evidência.')).toBeInTheDocument()
  })

  it('shows when the briefing was generated and fetches it again on «Atualizar»', async () => {
    const { api } = renderPanel({ [`GET ${BRIEFING_PATH}`]: BRIEFING })
    fireEvent.click(await screen.findByRole('button', { name: /Contexto do cliente/ }))
    expect(screen.getByText(/Atualizado em/)).toBeInTheDocument()
    expect(api).toHaveBeenCalledTimes(1)

    fireEvent.click(screen.getByRole('button', { name: 'Atualizar o contexto do cliente' }))
    await waitFor(() => expect(api).toHaveBeenCalledTimes(2))
  })

  it('announces the loading and the update politely', async () => {
    renderPanel({ [`GET ${BRIEFING_PATH}`]: BRIEFING })
    const live = () => screen.getAllByRole('status').find((el) => el.getAttribute('aria-live') === 'polite' && /contexto do cliente/i.test(el.textContent ?? ''))
    expect(live()).toHaveTextContent('A carregar o contexto do cliente')
    await screen.findByRole('button', { name: /2 para ver/ })
    await waitFor(() => expect(live()).toHaveTextContent('Contexto do cliente atualizado'))
  })

  it('offers a retry when the briefing cannot be loaded', async () => {
    let calls = 0
    const { api } = renderPanel({
      [`GET ${BRIEFING_PATH}`]: () => (++calls === 1 ? new ApiError(500, BRIEFING_PATH, undefined, { code: 'X', detail: 'falhou' }) : BRIEFING),
    })
    const toggle = await screen.findByRole('button', { name: /Não foi possível carregar/ })
    fireEvent.click(toggle)
    expect(await screen.findByText(/Não foi possível carregar o contexto deste cliente/)).toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: 'Tentar de novo' }))
    await screen.findByRole('button', { name: /2 para ver/ })
    expect(api).toHaveBeenCalledTimes(2)
  })

  it('says so when there is nothing to show', async () => {
    renderPanel({ [`GET ${BRIEFING_PATH}`]: { ...BRIEFING, sections: [], nextActions: [] } })
    fireEvent.click(await screen.findByRole('button', { name: /Contexto do cliente/ }))
    expect(screen.getByText('Ainda não há informação sobre este cliente.')).toBeInTheDocument()
  })
})

describe('ClientBriefingPanel column', () => {
  it('is always open, with the client name as its heading', async () => {
    renderPanel({ [`GET ${BRIEFING_PATH}`]: BRIEFING }, { variant: 'column' })
    const aside = await screen.findByRole('complementary', { name: 'Contexto do cliente' })
    expect(within(aside).getByRole('heading', { name: 'Componentes Águeda' })).toBeInTheDocument()
    expect(await within(aside).findByRole('link', { name: 'Riscos altos: 2' })).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /Contexto do cliente:/ })).not.toBeInTheDocument()
  })
})

describe('ClientBriefingPanel questions', () => {
  it('hands a question about a section to the composer, once per click, without sending anything', async () => {
    const onAsk = vi.fn()
    const { api } = renderPanel({ [`GET ${BRIEFING_PATH}`]: BRIEFING }, { onAsk })
    fireEvent.click(await screen.findByRole('button', { name: /Contexto do cliente/ }))

    fireEvent.click(within(screen.getByRole('region', { name: 'Avaliação' })).getByRole('button', { name: /Perguntar ao assistente/ }))

    expect(onAsk).toHaveBeenCalledTimes(1)
    expect(onAsk).toHaveBeenCalledWith(expect.stringContaining('Avaliação'))
    expect(api.mock.calls.filter(([, init]) => init?.method === 'POST')).toHaveLength(0)
  })

  it('has no «Perguntar ao assistente» when there is no composer to fill', async () => {
    renderPanel({ [`GET ${BRIEFING_PATH}`]: BRIEFING })
    fireEvent.click(await screen.findByRole('button', { name: /Contexto do cliente/ }))
    expect(screen.queryByRole('button', { name: /Perguntar ao assistente/ })).not.toBeInTheDocument()
  })
})
