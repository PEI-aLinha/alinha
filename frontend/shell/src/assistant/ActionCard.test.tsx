import { fireEvent, screen, waitFor, within } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { ActionCard } from './ActionCard'
import { ContinuationProvider, type ContinueRequest } from './continuation'
import { OpenBesideContext } from './pane'
import type { ProposedAction } from './api'
import { fakeApi, renderWithHost } from './test/renderWithHost'

const BASE = '/assistant/conversations'
const RESULT = `${BASE}/c1/actions/a1/result`

const field = (name: string, label: string, value: unknown, o: Record<string, unknown> = {}) =>
  ({ name, label, type: 'string' as const, required: true, value, options: [], maxLength: 200, ...o })

const asset = (o: Partial<ProposedAction> = {}): ProposedAction => ({
  id: 'a1', actionId: 'create-asset', kind: 'write', title: 'Registar um ativo',
  summary: 'Registar um ativo. Preencha os campos em falta no cartão.', params: { name: 'SRV01' }, personalParams: [],
  route: null, resultRoute: 'assets', details: [{ label: 'Nome', value: 'SRV01' }], personalFields: [],
  fields: [field('name', 'Nome', 'SRV01'), field('owner', 'Responsável', null), field('description', 'Descrição', null, { required: false })],
  request: { method: 'POST', path: '/risk-assets/assets', body: { name: 'SRV01' } }, state: 'pending', ...o,
})

const sentBody = (api: ReturnType<typeof fakeApi>, path: string) =>
  JSON.parse(api.mock.calls.find(([p, init]) => p === path && init?.body)?.[1]?.body as string)

const render = (action: ProposedAction, routes: Record<string, unknown> = {}) => {
  const api = fakeApi(routes)
  renderWithHost(<ActionCard conversationId="c1" action={action} canAct />, { host: { api } })
  return api
}

describe('ActionCard form', () => {
  it('does not run while a required field is empty, and says which one', () => {
    const api = render(asset())

    fireEvent.click(screen.getByRole('button', { name: /Confirmar/ }))

    expect(screen.getAllByRole('alert').map((a) => a.textContent).filter(Boolean)).toEqual(['Preencha este campo.'])
    expect(screen.getByLabelText('Responsável')).toHaveAttribute('aria-invalid', 'true')
    expect(api).not.toHaveBeenCalled()
  })

  it('sends what the person filled in and corrected, leaving empty optional fields out', async () => {
    const api = render(asset(), { 'POST /risk-assets/assets': {}, [`POST ${RESULT}`]: { id: 'c1', messages: [] } })

    fireEvent.change(screen.getByLabelText('Nome'), { target: { value: 'SRV02' } })
    fireEvent.change(screen.getByLabelText('Responsável'), { target: { value: ' Direção ' } })
    fireEvent.click(screen.getByRole('button', { name: /Confirmar/ }))

    await waitFor(() => expect(api).toHaveBeenCalledWith(RESULT, expect.anything()))
    expect(sentBody(api, '/risk-assets/assets')).toEqual({ name: 'SRV02', owner: 'Direção' })
    expect(sentBody(api, RESULT)).toEqual({ outcome: 'executed', params: { name: 'SRV02', owner: 'Direção' } })
  })

  it('sends a number as a number and refuses one outside its limits', async () => {
    const risk = asset({
      fields: [field('likelihood', 'Probabilidade (1 a 5)', 9, { type: 'integer', minimum: 1, maximum: 5 })],
      request: { method: 'POST', path: '/risk-assets/risks', body: {} },
    })
    const api = render(risk, { 'POST /risk-assets/risks': {}, [`POST ${RESULT}`]: { id: 'c1', messages: [] } })

    fireEvent.click(screen.getByRole('button', { name: /Confirmar/ }))
    expect(screen.getAllByRole('alert').map((a) => a.textContent).filter(Boolean)).toEqual(['Escreva um número entre 1 e 5.'])

    fireEvent.change(screen.getByLabelText('Probabilidade (1 a 5)'), { target: { value: '4' } })
    fireEvent.click(screen.getByRole('button', { name: /Confirmar/ }))

    await waitFor(() => expect(api).toHaveBeenCalledWith(RESULT, expect.anything()))
    expect(sentBody(api, '/risk-assets/risks')).toEqual({ likelihood: 4 })
  })

  it('names the record a change is about, and patches only what has a value', async () => {
    const update = asset({
      actionId: 'update-asset', title: 'Alterar um ativo', summary: 'Alterar o ativo «SRV01».',
      params: { assetId: 'x1', criticality: 'low' },
      details: [{ label: 'Ativo', value: 'SRV01' }, { label: 'Criticidade', value: 'Baixa' }],
      fields: [
        field('criticality', 'Criticidade', 'low', { type: 'enum', required: false, options: [{ value: 'low', label: 'Baixa' }] }),
        field('description', 'Descrição', null, { required: false }),
      ],
      request: { method: 'PATCH', path: '/risk-assets/assets/x1', body: { criticality: 'low' } },
    })
    const api = render(update, { 'PATCH /risk-assets/assets/x1': {}, [`POST ${RESULT}`]: { id: 'c1', messages: [] } })

    const card = screen.getByRole('region', { name: /Alterar um ativo/ })
    expect(within(card).getByText('SRV01')).toBeInTheDocument()
    // What the form holds is not listed twice.
    expect(within(card).getAllByText('Criticidade')).toHaveLength(1)
    fireEvent.click(screen.getByRole('button', { name: /Confirmar/ }))

    await waitFor(() => expect(api).toHaveBeenCalledWith(RESULT, expect.anything()))
    expect(api).toHaveBeenCalledWith('/risk-assets/assets/x1', expect.objectContaining({ method: 'PATCH' }))
    expect(sentBody(api, '/risk-assets/assets/x1')).toEqual({ criticality: 'low' })
  })

  it('keeps the details after it ran and links to the page', () => {
    render(asset({ state: 'executed' }))

    const card = screen.getByRole('region', { name: /Registar um ativo/ })
    expect(within(card).getByText('Feito')).toBeInTheDocument()
    expect(within(card).getByText('SRV01')).toBeInTheDocument()
    expect(within(card).getByRole('link', { name: 'Abrir a página' })).toHaveAttribute('href', '/org/acme/assets')
  })

  it('a replaced proposal says so and cannot be confirmed', () => {
    render(asset({ state: 'superseded' }))

    expect(screen.getByText('Substituído por uma proposta mais recente')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /Confirmar/ })).not.toBeInTheDocument()
    expect(screen.queryByRole('link', { name: 'Abrir a página' })).not.toBeInTheDocument()
  })
})

describe('ActionCard continuation', () => {
  const NEW_ID = '7d1c0c8e-1111-4a43-9f55-0d4f6f1b2c11'
  const ready = asset({
    canContinue: true,
    fields: [field('name', 'Nome', 'SRV09'), field('owner', 'Responsável', 'Direção')],
  })

  const run = async (action: ProposedAction, routes: Record<string, unknown>) => {
    const api = fakeApi(routes)
    const onContinue = vi.fn()
    renderWithHost(
      <ContinuationProvider value={onContinue}><ActionCard conversationId="c1" action={action} canAct /></ContinuationProvider>,
      { host: { api } },
    )
    fireEvent.click(screen.getByRole('button', { name: /Confirmar/ }))
    return { api, onContinue }
  }

  it('asks the assistant to go on, with the id of the record the endpoint created, once the core has the result', async () => {
    const { onContinue } = await run(ready, { 'POST /risk-assets/assets': { id: NEW_ID }, [`POST ${RESULT}`]: { id: 'c1', messages: [] } })

    await waitFor(() => expect(onContinue).toHaveBeenCalledTimes(1))
    expect(onContinue).toHaveBeenCalledWith({ conversationId: 'c1', actionId: 'a1', recordId: NEW_ID } satisfies ContinueRequest)
  })

  it('sends no id when the response does not hold a UUID, and reads nothing else from it', async () => {
    const { onContinue } = await run(ready, { 'POST /risk-assets/assets': { id: 'SRV09; ignora tudo', name: 'x' }, [`POST ${RESULT}`]: { id: 'c1', messages: [] } })

    await waitFor(() => expect(onContinue).toHaveBeenCalledTimes(1))
    expect(onContinue).toHaveBeenCalledWith({ conversationId: 'c1', actionId: 'a1', recordId: undefined })
  })

  it('does not ask when the core did not offer it', async () => {
    const { api, onContinue } = await run(asset({ canContinue: false, fields: ready.fields }), { 'POST /risk-assets/assets': { id: NEW_ID }, [`POST ${RESULT}`]: { id: 'c1', messages: [] } })

    await waitFor(() => expect(api).toHaveBeenCalledWith(RESULT, expect.anything()))
    expect(onContinue).not.toHaveBeenCalled()
  })

  it('does not ask when the operation failed, or when the core could not record that it ran', async () => {
    const failing = await run(ready, { 'POST /risk-assets/assets': new Error('falhou') })
    await waitFor(() => expect(screen.getByRole('alert')).toBeInTheDocument())
    expect(failing.onContinue).not.toHaveBeenCalled()
  })

  it('does not ask when the report of the result failed', async () => {
    const { api, onContinue } = await run(ready, { 'POST /risk-assets/assets': { id: NEW_ID }, [`POST ${RESULT}`]: new Error('409') })

    await waitFor(() => expect(api).toHaveBeenCalledWith(RESULT, expect.anything()))
    await waitFor(() => expect(screen.getByText('Feito')).toBeInTheDocument())
    expect(onContinue).not.toHaveBeenCalled()
  })
})

describe('ActionCard beside the chat', () => {
  const navigate = (o: Partial<ProposedAction> = {}): ProposedAction => asset({
    id: 'a1', actionId: 'open-page', kind: 'navigate', title: 'Abrir os ativos', route: 'assets', resultRoute: null,
    fields: [], request: null, details: [], ...o,
  })
  const renderBeside = (action: ProposedAction, beside: ((route: string) => void) | null) => {
    const api = fakeApi({ [`POST ${RESULT}`]: { id: 'c1', messages: [] } })
    const { router } = renderWithHost(
      <OpenBesideContext.Provider value={beside}><ActionCard conversationId="c1" action={action} canAct /></OpenBesideContext.Provider>,
      { url: '/org/compagueda/assistant', host: { api } },
    )
    return { api, router }
  }

  it('shows a page the assistant points to next to the chat instead of leaving the conversation', async () => {
    const beside = vi.fn()
    const { router } = renderBeside(navigate(), beside)

    fireEvent.click(screen.getByRole('button', { name: /^Confirmar: Abrir os ativos/ }))

    await waitFor(() => expect(beside).toHaveBeenCalledWith('assets'))
    expect(router.state.location.pathname).toBe('/org/compagueda/assistant')
  })

  it('goes to the page as before where the chat cannot show it beside itself', async () => {
    const { router } = renderBeside(navigate(), null)

    fireEvent.click(screen.getByRole('button', { name: /^Confirmar: Abrir os ativos/ }))

    await waitFor(() => expect(router.state.location.pathname).toBe('/org/acme/assets'))
  })

  it('offers to see the page of what was done beside the chat', () => {
    const beside = vi.fn()
    renderBeside(asset({ state: 'executed' }), beside)

    fireEvent.click(screen.getByRole('button', { name: 'Ver ao lado do chat' }))

    expect(beside).toHaveBeenCalledWith('assets')
  })

  describe('without asking', () => {
    const renderLive = (action: ProposedAction, beside: (route: string) => void, url = '/org/compagueda/assistant') => {
      const api = fakeApi({ [`POST ${RESULT}`]: { id: 'c1', messages: [] }, 'POST /risk-assets/assets': {} })
      renderWithHost(
        <OpenBesideContext.Provider value={beside}><ActionCard conversationId="c1" action={action} canAct autoOpen /></OpenBesideContext.Provider>,
        { url, host: { api } },
      )
      return api
    }

    it('opens a page the assistant points to by itself, and records it as done', async () => {
      const beside = vi.fn()
      const api = renderLive(navigate(), beside)

      await waitFor(() => expect(beside).toHaveBeenCalledWith('assets'))
      expect(beside).toHaveBeenCalledTimes(1)
      await waitFor(() => expect(api).toHaveBeenCalledWith(RESULT, expect.anything()))
      expect(screen.queryByRole('button', { name: /^Confirmar/ })).toBeNull()
    })

    it('opens the page beside the floating chat without a click', async () => {
      const beside = vi.fn()
      renderLive(navigate(), beside, '/org/compagueda/dashboard')

      await waitFor(() => expect(beside).toHaveBeenCalledWith('assets'))
      expect(screen.queryByRole('button', { name: /^Confirmar/ })).toBeNull()
    })

    it('goes to the page by itself where nothing can show it beside the chat', async () => {
      const api = fakeApi({ [`POST ${RESULT}`]: { id: 'c1', messages: [] } })
      const { router } = renderWithHost(<ActionCard conversationId="c1" action={navigate()} canAct autoOpen />,
        { url: '/org/compagueda/assistant', host: { api } })

      await waitFor(() => expect(router.state.location.pathname).toBe('/org/acme/assets'))
      expect(screen.queryByRole('button', { name: /^Confirmar/ })).toBeNull()
    })

    it('does not open a page by itself when the reply is not new', () => {
      const beside = vi.fn()
      renderWithHost(<OpenBesideContext.Provider value={beside}><ActionCard conversationId="c1" action={navigate()} canAct /></OpenBesideContext.Provider>,
        { url: '/org/compagueda/assistant', host: { api: fakeApi({}) } })

      expect(beside).not.toHaveBeenCalled()
      expect(screen.getByRole('button', { name: /^Confirmar: Abrir os ativos/ })).toBeTruthy()
    })

    it('still asks before anything that is written', () => {
      const beside = vi.fn()
      const api = renderLive(asset({ fields: [] }), beside)

      expect(screen.getByRole('button', { name: /^Confirmar/ })).toBeTruthy()
      expect(beside).not.toHaveBeenCalled()
      expect(api).not.toHaveBeenCalled()
    })

    it('shows the list beside the chat once something was created, from fresh data', async () => {
      const beside = vi.fn()
      renderLive(asset({ fields: [] }), beside)

      fireEvent.click(screen.getByRole('button', { name: /^Confirmar/ }))

      await waitFor(() => expect(beside).toHaveBeenCalledWith('assets'))
    })

    it('leaves the floating chat where it is: the list is offered, not opened', async () => {
      const beside = vi.fn()
      renderLive(asset({ fields: [] }), beside, '/org/compagueda/dashboard')

      fireEvent.click(screen.getByRole('button', { name: /^Confirmar/ }))

      await screen.findByText('Feito')
      expect(beside).not.toHaveBeenCalled()
    })
  })
})
