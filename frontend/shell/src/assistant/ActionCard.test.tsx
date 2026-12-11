import { fireEvent, screen, waitFor, within } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import { ActionCard } from './ActionCard'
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
