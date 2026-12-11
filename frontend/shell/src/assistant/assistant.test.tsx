import { useState } from 'react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { ApiError, type PluginHost } from '@alinha/plugin-sdk'
import type { Conversation, Message, ProposedAction } from './api'
import { areaBase, areaPath, pageRoute } from './area'
import { fakeApi, renderWithHost } from './test/renderWithHost'
import { ChatWidget } from './ChatWidget'
import { Markdown } from './Markdown'

const BASE = '/assistant/conversations'
const NOW = '2026-12-01T10:00:00Z'
const client: { can: PluginHost['can'] } = { can: (_resource, action) => action !== 'review' }

const message = (o: Partial<Message> = {}): Message => ({
  id: 'm1', role: 'user', text: 'Pergunta', sources: [], organizationSources: [], aiGenerated: false, notAnswered: false,
  heldForReview: false, edited: false, createdAt: NOW, ...o,
})
const conversation = (o: Partial<Conversation> = {}): Conversation => ({
  id: 'c1', kind: 'question', topic: 'Sobre ativos', status: 'open', mine: true, createdAt: NOW, updatedAt: NOW, messages: [], ...o,
})
const listOf = (...conversations: Conversation[]) => ({ consultantEmail: 'ana@consultora.pt', conversations })
const action = (o: Partial<ProposedAction> = {}): ProposedAction => ({
  id: 'a1', actionId: 'create-asset', kind: 'write', title: 'Registar o ativo Servidor', summary: 'Vou registar o ativo «Servidor».',
  params: { name: 'Servidor', criticality: 'high' }, personalParams: [], route: null,
  details: [{ label: 'Nome', value: 'Servidor' }, { label: 'Criticidade', value: 'Alta' }], personalFields: [],
  request: { method: 'POST', path: '/risk-assets/assets', body: { name: 'Servidor' } }, state: 'pending', ...o,
})
const withAction = (a: ProposedAction, o: Partial<Conversation> = {}) => conversation({
  messages: [message(), message({ id: 'm2', role: 'assistant', text: 'Posso registar.', aiGenerated: true, answerKind: 'conversation', proposedActions: [a] })], ...o,
})

function Harness() {
  const [open, setOpen] = useState(true)
  return <ChatWidget open={open} onOpenChange={setOpen} />
}
const body = (api: ReturnType<typeof fakeApi>, path: string) =>
  JSON.parse(api.mock.calls.find(([p, init]) => p === path && init?.body)?.[1]?.body as string)
const callsTo = (api: ReturnType<typeof fakeApi>, path: string) => api.mock.calls.filter(([p]) => p === path).length

afterEach(() => vi.useRealTimers())

/** Opens «Histórico», the list of conversations. */
async function openHistory() {
  await screen.findByRole('log', { name: 'Mensagens' }) // the composer takes the focus when the thread appears
  fireEvent.click(await screen.findByRole('button', { name: 'Histórico' }))
  return screen.findByRole('dialog', { name: 'Histórico de conversas' })
}
const entry = (history: HTMLElement, name: RegExp) => within(history).getByRole('button', { name })
const showSources = async () => fireEvent.click(await screen.findByRole('button', { name: /^\d+ fontes?$/ }))

describe('Markdown subset', () => {
  it('renders bold, italic, code, lists and line breaks as elements', () => {
    const { container } = render(<Markdown text={'Isto é **importante** e *útil* com `código`.\nOutra linha\n\n- um\n- dois\n\n1. primeiro\n2. segundo'} />)
    expect(container.querySelector('strong')).toHaveTextContent('importante')
    expect(container.querySelector('em')).toHaveTextContent('útil')
    expect(container.querySelector('code')).toHaveTextContent('código')
    expect(container.querySelector('br')).toBeInTheDocument()
    expect(within(container.querySelector('ul') as HTMLElement).getAllByRole('listitem')).toHaveLength(2)
    expect(container.querySelector('ol')?.children).toHaveLength(2)
  })

  it('never injects HTML and does not make links', () => {
    const { container } = render(<Markdown text={'<img src=x onerror="alert(1)"> <script>x</script> [site](https://evil.example) **<b>x</b>**'} />)
    expect(container.querySelector('img, script, b, a')).toBeNull()
    expect(container).toHaveTextContent('<img src=x onerror="alert(1)">')
    expect(container).toHaveTextContent('[site](https://evil.example)')
  })
})

describe('area helpers', () => {
  it('finds the page relative to the area', () => {
    expect(pageRoute('/org/acme/assessment/results', 'acme')).toBe('assessment/results')
    expect(pageRoute('/portfolio/acme/risks', 'acme')).toBe('risks')
    expect(pageRoute('/portfolio/risks', 'acme')).toBeUndefined()
    expect(pageRoute('/org/acme/risks', undefined)).toBeUndefined()
    expect(areaBase('/portfolio/acme/risks')).toBe('/portfolio')
    expect(areaBase('/org/acme')).toBe('/org')
    expect(areaPath('/portfolio/acme/risks', 'acme', '/assets')).toBe('/portfolio/acme/assets')
  })
})

describe('honest copy and suggestions', () => {
  it('says what the assistant can do, and the header no longer claims RGPD and AI Act', async () => {
    renderWithHost(<Harness />, { host: { ...client, api: fakeApi({ [`GET ${BASE}`]: listOf() }) } })
    expect(await screen.findByRole('heading', { name: 'Olá, Rui. Em que posso ajudar?' })).toBeInTheDocument()
    expect(screen.getByText('Pergunte, peça um rascunho ou mande-me fazer uma operação.')).toBeInTheDocument()
    expect(screen.queryByText(/RGPD/)).not.toBeInTheDocument()
    for (const name of ['O que é a NIS2?', 'Registar um ativo', 'Redigir uma política', 'Em que ponto está a avaliação?']) {
      expect(screen.getByRole('button', { name })).toBeInTheDocument()
    }
  })
})

describe('page route', () => {
  it('sends the page relative to the area with the message', async () => {
    const api = fakeApi({ [`GET ${BASE}`]: listOf(conversation()), [`POST ${BASE}/c1/messages`]: conversation() })
    renderWithHost(<Harness />, { host: { ...client, api }, url: '/portfolio/acme/risks' })
    fireEvent.change(await screen.findByRole('textbox', { name: 'A sua pergunta' }), { target: { value: 'Olá' } })
    fireEvent.click(screen.getByRole('button', { name: 'Enviar mensagem' }))
    await waitFor(() => expect(api).toHaveBeenCalledWith(`${BASE}/c1/messages`, expect.anything()))
    expect(body(api, `${BASE}/c1/messages`)).toEqual({ text: 'Olá', page: { route: 'risks' } })
  })
})

describe('action cards', () => {
  const result = (api: ReturnType<typeof fakeApi>) => body(api, `${BASE}/c1/actions/a1/result`)

  it('write: asks nothing on its own, calls the endpoint on Confirmar, then reports executed', async () => {
    const api = fakeApi({
      [`GET ${BASE}`]: listOf(withAction(action())),
      'POST /risk-assets/assets': { id: 'x' },
      [`POST ${BASE}/c1/actions/a1/result`]: withAction(action({ state: 'executed' })),
    })
    renderWithHost(<Harness />, { host: { ...client, api } })
    const card = await screen.findByRole('region', { name: /Operação proposta: Registar o ativo Servidor/ })
    expect(within(card).getByText(/Proposta pela IA/)).toBeInTheDocument()
    expect(within(card).getByText('Vou registar o ativo «Servidor».')).toBeInTheDocument()
    expect(within(card).getByText('Criticidade')).toBeInTheDocument()
    expect(within(card).getByText('Alta')).toBeInTheDocument()
    expect(within(card).queryByText('Criticality')).not.toBeInTheDocument()
    expect(callsTo(api, '/risk-assets/assets')).toBe(0)

    fireEvent.click(within(card).getByRole('button', { name: /Confirmar/ }))

    await waitFor(() => expect(api).toHaveBeenCalledWith(`${BASE}/c1/actions/a1/result`, expect.anything()))
    const init = api.mock.calls.find(([p]) => p === '/risk-assets/assets')?.[1] as RequestInit
    expect(init.method).toBe('POST')
    expect(init.headers).toEqual({ 'Content-Type': 'application/json' })
    expect(JSON.parse(init.body as string)).toEqual({ name: 'Servidor' })
    expect(result(api)).toEqual({ outcome: 'executed' })
    expect(await screen.findByText('Feito')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /Confirmar/ })).not.toBeInTheDocument()
  })

  it('write: a personal value is required, typed in the card and only goes into the request body', async () => {
    const a = action({ actionId: 'invite', personalParams: ['email'], personalFields: [{ name: 'email', label: 'E-mail do convidado' }], request: { method: 'POST', path: '/organization/invitations', body: { role: 'analyst' } } })
    const api = fakeApi({
      [`GET ${BASE}`]: listOf(withAction(a)),
      'POST /organization/invitations': {},
      [`POST ${BASE}/c1/actions/a1/result`]: withAction({ ...a, state: 'executed' }),
    })
    renderWithHost(<Harness />, { host: { ...client, api } })
    const confirm = await screen.findByRole('button', { name: /Confirmar/ })

    fireEvent.click(confirm)
    expect(await screen.findByText('Preencha este campo.')).toBeInTheDocument()
    expect(callsTo(api, '/organization/invitations')).toBe(0)

    fireEvent.change(screen.getByLabelText('E-mail do convidado'), { target: { value: 'rui@acme.pt' } })
    fireEvent.click(confirm)

    await waitFor(() => expect(api).toHaveBeenCalledWith(`${BASE}/c1/actions/a1/result`, expect.anything()))
    expect(body(api, '/organization/invitations')).toEqual({ role: 'analyst', email: 'rui@acme.pt' })
    expect(JSON.stringify(api.mock.calls.filter(([p]) => p.startsWith(BASE)))).not.toContain('rui@acme.pt')
  })

  it('write failure: shows the message and lets the person try again, reporting only the final outcome', async () => {
    let fail = true
    const api = fakeApi({
      [`GET ${BASE}`]: listOf(withAction(action())),
      'POST /risk-assets/assets': () => (fail ? new ApiError(422, '/risk-assets/assets', undefined, { code: 'X', detail: 'Já existe um ativo com esse nome.' }) : {}),
      [`POST ${BASE}/c1/actions/a1/result`]: withAction(action({ state: 'executed' })),
    })
    renderWithHost(<Harness />, { host: { ...client, api } })
    fireEvent.click(await screen.findByRole('button', { name: /Confirmar/ }))

    expect(await screen.findByText('Já existe um ativo com esse nome.')).toHaveAttribute('role', 'alert')
    // Nothing is final yet: the core would refuse (409) to record the success of the retry.
    expect(callsTo(api, `${BASE}/c1/actions/a1/result`)).toBe(0)
    expect(screen.getByRole('button', { name: /Confirmar/ })).toBeEnabled()

    fail = false
    fireEvent.click(screen.getByRole('button', { name: /Confirmar/ }))
    expect(await screen.findByText('Feito')).toBeInTheDocument()
    expect(result(api)).toEqual({ outcome: 'executed' })
  })

  it('write failure: giving up reports failed', async () => {
    const api = fakeApi({
      [`GET ${BASE}`]: listOf(withAction(action())),
      'POST /risk-assets/assets': new ApiError(422, '/risk-assets/assets', undefined, { code: 'X', detail: 'Falhou.' }),
      [`POST ${BASE}/c1/actions/a1/result`]: withAction(action({ state: 'failed' })),
    })
    renderWithHost(<Harness />, { host: { ...client, api } })
    fireEvent.click(await screen.findByRole('button', { name: /Confirmar/ }))
    await screen.findByText('Falhou.')
    fireEvent.click(screen.getByRole('button', { name: /Agora não/ }))
    expect(await screen.findByText('Não foi possível concluir')).toBeInTheDocument()
    expect(result(api)).toEqual({ outcome: 'failed' })
  })

  it('keeps working with personalParams alone (no personalFields): a generic label', async () => {
    const a = action({ personalParams: ['phone'], personalFields: [] })
    renderWithHost(<Harness />, { host: { ...client, api: fakeApi({ [`GET ${BASE}`]: listOf(withAction(a)) }) } })
    expect(await screen.findByLabelText('Telefone')).toBeInTheDocument()
  })

  it('navigate: goes to the page in the client area, then reports executed', async () => {
    const a = action({ kind: 'navigate', route: 'assets', request: null, title: 'Abrir os ativos', params: {} })
    const api = fakeApi({ [`GET ${BASE}`]: listOf(withAction(a)), [`POST ${BASE}/c1/actions/a1/result`]: withAction({ ...a, state: 'executed' }) })
    const { router } = renderWithHost(<Harness />, { host: { ...client, api }, url: '/org/acme/dashboard' })
    fireEvent.click(await screen.findByRole('button', { name: /Confirmar/ }))
    await waitFor(() => expect(router.state.location.pathname).toBe('/org/acme/assets'))
    await waitFor(() => expect(result(api)).toEqual({ outcome: 'executed' }))
  })

  it('navigate: stays in the consultant area', async () => {
    const a = action({ kind: 'navigate', route: 'assets', request: null, params: {} })
    const api = fakeApi({ [`GET ${BASE}`]: listOf(withAction(a)), [`POST ${BASE}/c1/actions/a1/result`]: withAction({ ...a, state: 'executed' }) })
    const { router } = renderWithHost(<Harness />, { host: { api }, url: '/portfolio/acme/risks' })
    fireEvent.click(await screen.findByRole('button', { name: /Confirmar/ }))
    await waitFor(() => expect(router.state.location.pathname).toBe('/portfolio/acme/assets'))
  })

  it('Agora não reports dismissed and runs nothing', async () => {
    const api = fakeApi({ [`GET ${BASE}`]: listOf(withAction(action())), [`POST ${BASE}/c1/actions/a1/result`]: withAction(action({ state: 'dismissed' })) })
    renderWithHost(<Harness />, { host: { ...client, api } })
    fireEvent.click(await screen.findByRole('button', { name: /Agora não/ }))
    expect(await screen.findByText('Não executado')).toBeInTheDocument()
    expect(result(api)).toEqual({ outcome: 'dismissed' })
    expect(callsTo(api, '/risk-assets/assets')).toBe(0)
  })

  it('shows a settled action read-only, and no buttons to a consultant reading a client conversation', async () => {
    const done = withAction(action({ state: 'executed' }))
    const theirs = withAction(action(), { id: 'c2', topic: 'Do cliente', mine: false })
    renderWithHost(<Harness />, { host: { api: fakeApi({ [`GET ${BASE}`]: listOf(done, theirs) }) } })
    expect(await screen.findByText('Feito')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /Confirmar/ })).not.toBeInTheDocument()
    fireEvent.click(entry(await openHistory(), /^Do cliente/))
    expect(await screen.findByText('Vou registar o ativo «Servidor».')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /Confirmar/ })).not.toBeInTheDocument()
  })
})

describe('handoff', () => {
  const handedOff = (o: Partial<Conversation> = {}) => conversation({
    status: 'handed_off', handoff: { reason: 'requested', at: NOW, active: true }, ...o,
    messages: [message(), message({ id: 'c', role: 'consultant', text: 'Olá, sou a Ana.' })],
  })

  const CONSULTANT = 'Falar com a equipa de consultoria'

  it('offers the consultant once, as an e-mail with the last question, whatever the assistant suggested', async () => {
    const asked = conversation({ messages: [
      message({ text: 'Primeira' }),
      message({ id: 'm2', role: 'assistant', text: 'Não sei.', aiGenerated: true, notAnswered: true, handoffSuggested: true }),
      message({ id: 'm3', text: 'Pergunta difícil' }),
      message({ id: 'm4', role: 'assistant', text: 'Também não.', aiGenerated: true, notAnswered: true, handoffSuggested: true }),
    ] })
    renderWithHost(<Harness />, { host: { ...client, api: fakeApi({ [`GET ${BASE}`]: listOf(asked) }) } })

    const link = await screen.findByRole('link', { name: CONSULTANT })
    expect(screen.getAllByRole('link', { name: CONSULTANT })).toHaveLength(1)
    expect(link).toHaveAttribute('href', expect.stringContaining('mailto:ana@consultora.pt'))
    expect(link.getAttribute('href')).toContain(encodeURIComponent('Pergunta difícil'))
    expect(screen.queryByRole('button', { name: CONSULTANT })).not.toBeInTheDocument()
    expect(screen.queryByRole('region', { name: 'Sugestão do assistente' })).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Precisa de mais ajuda?' })).not.toBeInTheDocument()
  })

  it('offers the e-mail before the person has written', async () => {
    renderWithHost(<Harness />, { host: { ...client, api: fakeApi({ [`GET ${BASE}`]: listOf() }) } })
    const link = await screen.findByRole('link', { name: CONSULTANT })
    expect(link).toHaveAttribute('href', expect.stringContaining('mailto:ana@consultora.pt'))
  })

  it('keeps writing to the team while handed off, with no assistant typing', async () => {
    let answer: (c: Conversation) => void = () => {}
    const api = fakeApi({ [`GET ${BASE}`]: listOf(handedOff()), [`POST ${BASE}/c1/messages`]: () => new Promise((r) => { answer = r }) })
    renderWithHost(<Harness />, { host: { ...client, api } })
    expect(await screen.findByText('Equipa de consultoria')).toBeInTheDocument()
    fireEvent.change(screen.getByRole('textbox', { name: 'A sua pergunta' }), { target: { value: 'Obrigado' } })
    fireEvent.click(screen.getByRole('button', { name: 'Enviar mensagem' }))
    await waitFor(() => expect(callsTo(api, `${BASE}/c1/messages`)).toBe(1))
    expect(screen.queryByRole('status', { name: 'O assistente está a escrever' })).not.toBeInTheDocument()
    answer(handedOff())
  })

  it('a consultant has no handoff button in their own conversation', async () => {
    renderWithHost(<Harness />, { host: { api: fakeApi({ [`GET ${BASE}`]: listOf(conversation({ messages: [message()] })) }) } })
    await screen.findByText('Pergunta')
    expect(screen.queryByRole('button', { name: 'Falar com a equipa de consultoria' })).not.toBeInTheDocument()
  })

  it('a consultant replies and hands back', async () => {
    const theirs = handedOff({ mine: false })
    const api = fakeApi({
      [`GET ${BASE}`]: listOf(theirs),
      [`POST ${BASE}/c1/reply`]: { ...theirs, messages: [...theirs.messages, message({ id: 'r', role: 'consultant', text: 'Vou ver.' })] },
      [`POST ${BASE}/c1/handback`]: { ...theirs, status: 'open', handoff: { reason: 'requested', at: NOW, active: false } },
    })
    renderWithHost(<Harness />, { host: { api } })
    expect(await screen.findByText(/O cliente pediu ajuda/)).toBeInTheDocument()
    const box = screen.getByRole('textbox', { name: 'Resposta ao cliente' })
    expect(box).toHaveAttribute('maxlength', '1000')
    fireEvent.change(box, { target: { value: 'Vou ver.' } })
    fireEvent.click(screen.getByRole('button', { name: 'Enviar ao cliente' }))
    await screen.findByText('Vou ver.')
    expect(body(api, `${BASE}/c1/reply`)).toEqual({ text: 'Vou ver.' })
    expect(box).toHaveValue('')

    fireEvent.click(screen.getByRole('button', { name: 'Devolver ao assistente' }))
    await waitFor(() => expect(callsTo(api, `${BASE}/c1/handback`)).toBe(1))
    await waitFor(() => expect(screen.queryByRole('button', { name: 'Devolver ao assistente' })).not.toBeInTheDocument())
  })

  it('marks handed off conversations in the list, for both sides', async () => {
    renderWithHost(<Harness />, { host: { api: fakeApi({ [`GET ${BASE}`]: listOf(handedOff({ mine: false, topic: 'Cliente' }), handedOff({ id: 'c2', topic: 'Minha' })) }) } })
    const tabs = within(await openHistory()).getAllByRole('listitem')
    expect(within(tabs[0]).getByText('Pede ajuda')).toBeInTheDocument()
    expect(within(tabs[1]).getByText('Com a equipa')).toBeInTheDocument()
  })

  it('keeps the awaiting review mark', async () => {
    renderWithHost(<Harness />, { host: { api: fakeApi({ [`GET ${BASE}`]: listOf(conversation({ status: 'awaiting_review', mine: false })) }) } })
    await screen.findByRole('textbox', { name: /Mensagem para o cliente|A sua pergunta/ })
    expect(within(await openHistory()).getByText('à espera de revisão')).toBeInTheDocument()
  })
})

describe('answer kinds', () => {
  it('shows guidance under the one AI line, without badges or sources, as Markdown', async () => {
    const guided = conversation({ messages: [message(), message({
      id: 'm2', role: 'assistant', aiGenerated: true, answerKind: 'guidance', sources: ['Diretiva art. 21.º'],
      text: 'Comece por **listar** os ativos:\n- servidores\n- portáteis',
    })] })
    renderWithHost(<Harness />, { host: { ...client, api: fakeApi({ [`GET ${BASE}`]: listOf(guided) }) } })
    const article = await screen.findByRole('article', { name: 'Resposta do assistente' })
    expect(screen.queryByText(/Gerado por IA|Orientação geral/)).not.toBeInTheDocument()
    expect(screen.getByText(/Respostas geradas por IA, podem ter erros\./)).toBeInTheDocument()
    expect(within(article).queryByRole('button', { name: /fonte/ })).not.toBeInTheDocument()
    expect(within(article).queryByRole('list', { name: 'Fontes da resposta' })).not.toBeInTheDocument()
    expect(article.querySelector('strong')).toHaveTextContent('listar')
    expect(within(article).getAllByRole('listitem')).toHaveLength(2)
  })
})

describe('polling', () => {
  const POLL = 8000
  const setup = async (c: Conversation, open = true) => {
    vi.useFakeTimers({ shouldAdvanceTime: true })
    const api = fakeApi({ [`GET ${BASE}`]: listOf(c) })
    function Toggle() {
      const [o, setO] = useState(open)
      return <><button onClick={() => setO((v) => !v)}>alternar</button><ChatWidget open={o} onOpenChange={setO} /></>
    }
    renderWithHost(<Toggle />, { host: { ...client, api } })
    await waitFor(() => expect(callsTo(api, BASE)).toBe(1))
    return api
  }

  it('refreshes a handed off conversation while the panel is open', async () => {
    const api = await setup(conversation({ status: 'handed_off' }))
    await act(async () => { await vi.advanceTimersByTimeAsync(POLL + 200) })
    expect(callsTo(api, BASE)).toBeGreaterThanOrEqual(2)
  })

  it('refreshes one that awaits review', async () => {
    const api = await setup(conversation({ status: 'awaiting_review' }))
    await act(async () => { await vi.advanceTimersByTimeAsync(POLL + 200) })
    expect(callsTo(api, BASE)).toBeGreaterThanOrEqual(2)
  })

  it('does not poll an open conversation', async () => {
    const api = await setup(conversation())
    await act(async () => { await vi.advanceTimersByTimeAsync(POLL * 3) })
    expect(callsTo(api, BASE)).toBe(1)
  })

  it('stops polling when the panel closes', async () => {
    const api = await setup(conversation({ status: 'handed_off' }))
    fireEvent.click(screen.getByRole('button', { name: 'alternar' }))
    const before = callsTo(api, BASE)
    await act(async () => { await vi.advanceTimersByTimeAsync(POLL * 3) })
    expect(callsTo(api, BASE)).toBe(before)
  })
})

const assistantReply = (o: Partial<Message> = {}) => message({
  id: 'm2', role: 'assistant', text: 'Resposta.', aiGenerated: true, answerKind: 'legal', sources: ['NIS2 art. 21'], ...o,
})

describe('source excerpts', () => {
  const url = '/assistant/sources?reference=NIS2%20art.%2021'

  it('opens the excerpt of a source on click, as plain text', async () => {
    const api = fakeApi({
      [`GET ${BASE}`]: listOf(conversation({ messages: [message(), assistantReply()] })),
      [url]: { reference: 'NIS2 art. 21', text: 'As entidades devem <b>adotar</b> medidas.' },
    })
    renderWithHost(<Harness />, { host: { ...client, api } })
    await showSources()
    const chip = screen.getByRole('button', { name: /NIS2 art\. 21/ })
    expect(callsTo(api, url)).toBe(0)

    fireEvent.click(chip)

    const region = await screen.findByRole('region', { name: 'Texto da fonte NIS2 art. 21' })
    expect(await within(region).findByText('As entidades devem <b>adotar</b> medidas.')).toBeInTheDocument()
    expect(region.querySelector('b')).toBeNull()
    fireEvent.click(chip)
    expect(screen.queryByRole('region', { name: /Texto da fonte/ })).not.toBeInTheDocument()
  })

  it('says so when the source is unknown or the service fails', async () => {
    const api = fakeApi({
      [`GET ${BASE}`]: listOf(conversation({ messages: [message(), assistantReply()] })),
      [url]: new ApiError(404, url, undefined, { code: 'NOT_FOUND', detail: 'x' }),
    })
    renderWithHost(<Harness />, { host: { ...client, api } })
    await showSources()
    fireEvent.click(screen.getByRole('button', { name: /NIS2 art\. 21/ }))
    expect(await screen.findByText('Não encontrámos o texto desta fonte.')).toHaveAttribute('role', 'alert')
  })

  it('shows loading, then a failure message', async () => {
    const api = fakeApi({
      [`GET ${BASE}`]: listOf(conversation({ messages: [message(), assistantReply()] })),
      [url]: new ApiError(502, url, undefined, { code: 'AI_UNAVAILABLE', detail: 'Indisponível.' }),
    })
    renderWithHost(<Harness />, { host: { ...client, api } })
    await showSources()
    fireEvent.click(screen.getByRole('button', { name: /NIS2 art\. 21/ }))
    expect(screen.getByText('A carregar o texto…')).toBeInTheDocument()
    expect(await screen.findByText(/Não foi possível mostrar o texto/)).toBeInTheDocument()
  })
})

describe('feedback', () => {
  const fb = `PUT ${BASE}/c1/messages/m2/feedback`

  it('rates up with one click and reflects the stored rating', async () => {
    let stored = assistantReply()
    const api = fakeApi({
      [`GET ${BASE}`]: () => listOf(conversation({ messages: [message(), stored] })),
      [fb]: (_p: string, init?: RequestInit) => (stored = assistantReply({ feedback: JSON.parse(init?.body as string) })),
    })
    renderWithHost(<Harness />, { host: { ...client, api } })
    const up = await screen.findByRole('button', { name: 'Resposta útil' })
    expect(up).toHaveAttribute('aria-pressed', 'false')

    fireEvent.click(up)

    await waitFor(() => expect(screen.getByRole('button', { name: 'Resposta útil' })).toHaveAttribute('aria-pressed', 'true'))
    expect(body(api, `${BASE}/c1/messages/m2/feedback`)).toEqual({ rating: 'up' })
    expect(api.mock.calls.find(([p]) => p === `${BASE}/c1/messages/m2/feedback`)?.[1]?.method).toBe('PUT')
  })

  it('thumbs down offers reasons and sends the chosen one', async () => {
    let stored = assistantReply()
    const api = fakeApi({
      [`GET ${BASE}`]: () => listOf(conversation({ messages: [message(), stored] })),
      [fb]: (_p: string, init?: RequestInit) => (stored = assistantReply({ feedback: JSON.parse(init?.body as string) })),
    })
    renderWithHost(<Harness />, { host: { ...client, api } })
    fireEvent.click(await screen.findByRole('button', { name: 'Resposta pouco útil' }))
    const reasons = await screen.findByRole('group', { name: 'O que correu mal?' })
    for (const name of ['Está errado', 'Está incompleto', 'Não ajuda', 'Não percebi', 'Outro motivo']) expect(within(reasons).getByRole('button', { name })).toBeInTheDocument()

    fireEvent.click(within(reasons).getByRole('button', { name: 'Está incompleto' }))

    await waitFor(() => expect(screen.queryByRole('group', { name: 'O que correu mal?' })).not.toBeInTheDocument())
    const last = JSON.parse(api.mock.calls.filter(([p]) => p === `${BASE}/c1/messages/m2/feedback`).at(-1)?.[1]?.body as string)
    expect(last).toEqual({ rating: 'down', reason: 'incomplete' })
    expect(await screen.findByText('Motivo: Está incompleto')).toBeInTheDocument()
  })

  it('shows a failure and is absent for a consultant reading a client conversation', async () => {
    const api = fakeApi({
      [`GET ${BASE}`]: listOf(conversation({ messages: [message(), assistantReply()] }), conversation({ id: 'c2', topic: 'Do cliente', mine: false, messages: [message(), assistantReply({ id: 'm3' })] })),
      [fb]: new ApiError(422, 'x', undefined, { code: 'X', detail: 'Não foi possível guardar.' }),
    })
    renderWithHost(<Harness />, { host: { api } })
    fireEvent.click(await screen.findByRole('button', { name: 'Resposta útil' }))
    expect(await screen.findByText('Não foi possível guardar.')).toBeInTheDocument()
    fireEvent.click(entry(await openHistory(), /^Do cliente/))
    await screen.findByRole('article', { name: 'Resposta do assistente' })
    expect(screen.queryByRole('button', { name: 'Resposta útil' })).not.toBeInTheDocument()
  })
})

describe('guided policy draft', () => {
  const POLICIES = [
    { id: 'password', title: 'Política de palavras-passe', description: 'Como proteger o acesso.', legislation: ['NIS2'], questions: [{ id: 'q1', label: 'Quem usa a rede?' }, { id: 'q2', label: 'Há acesso remoto?' }] },
  ]
  const draftConversation = (o: Partial<Conversation> = {}) => conversation({ id: 'p1', kind: 'policy_draft', topic: null, ...o })

  it('starts a policy_draft conversation, asks the questions and sends the answers', async () => {
    const held = draftConversation({
      status: 'awaiting_review',
      messages: [message({ id: 'u1', text: 'Política de palavras-passe' }), assistantReply({ id: 'a1', heldForReview: true, sources: [], text: '# Rascunho' }),
        message({ id: 'n1', role: 'notice', text: 'O rascunho vai ser revisto pela equipa.' })],
    })
    const api = fakeApi({
      [`GET ${BASE}`]: listOf(),
      [`POST ${BASE}`]: draftConversation(),
      '/assistant/policies': POLICIES,
      [`POST ${BASE}/p1/policy-draft`]: held,
    })
    renderWithHost(<Harness />, { host: { ...client, api } })
    fireEvent.click(await screen.findByRole('button', { name: 'Redigir uma política' }))
    await waitFor(() => expect(body(api, BASE)).toEqual({ kind: 'policy_draft' }))

    const form = await screen.findByRole('form', { name: 'Redigir uma política' })
    const submit = within(form).getByRole('button', { name: 'Pedir rascunho' })
    expect(submit).toBeDisabled()
    fireEvent.change(within(form).getByLabelText('Que política quer redigir?'), { target: { value: 'password' } })
    const q1 = within(form).getByLabelText('Quem usa a rede?')
    expect(q1).toHaveAttribute('maxlength', '500')
    fireEvent.change(q1, { target: { value: 'Dez pessoas' } })
    expect(within(form).getByText('11/500')).toBeInTheDocument()
    expect(submit).toBeEnabled()
    fireEvent.click(submit)

    await waitFor(() => expect(body(api, `${BASE}/p1/policy-draft`)).toEqual({ policyType: 'password', answers: [{ questionId: 'q1', answer: 'Dez pessoas' }] }))
    expect(await screen.findByText(/À espera de aprovação/)).toBeInTheDocument()
    expect(screen.queryByText('Rascunho')).not.toBeInTheDocument()
    expect(screen.queryByRole('form', { name: 'Redigir uma política' })).not.toBeInTheDocument()
  })

  it('shows a failure of the draft and keeps the answers', async () => {
    const api = fakeApi({
      [`GET ${BASE}`]: listOf(draftConversation()),
      '/assistant/policies': POLICIES,
      [`POST ${BASE}/p1/policy-draft`]: new ApiError(502, 'x', undefined, { code: 'AI_UNAVAILABLE', detail: 'O assistente falhou.' }),
    })
    renderWithHost(<Harness />, { host: { ...client, api } })
    const form = await screen.findByRole('form', { name: 'Redigir uma política' })
    fireEvent.change(await within(form).findByLabelText('Que política quer redigir?'), { target: { value: 'password' } })
    fireEvent.change(within(form).getByLabelText('Há acesso remoto?'), { target: { value: 'Sim' } })
    fireEvent.click(within(form).getByRole('button', { name: 'Pedir rascunho' }))
    expect(await within(form).findByText('O assistente falhou.')).toHaveAttribute('role', 'alert')
    expect(within(form).getByLabelText('Há acesso remoto?')).toHaveValue('Sim')
  })

  it('renders the approved Markdown reply', async () => {
    const approved = draftConversation({
      status: 'reviewed',
      messages: [message({ id: 'u1', text: 'Política' }), assistantReply({ id: 'a1', sources: [], text: '**Objetivo**\n\n- um\n- dois' })],
    })
    const { container } = renderWithHost(<Harness />, { host: { ...client, api: fakeApi({ [`GET ${BASE}`]: listOf(approved) }) } })
    await screen.findByRole('article', { name: 'Resposta do assistente' })
    expect(container.ownerDocument.querySelector('strong')).toHaveTextContent('Objetivo')
    expect(screen.queryByRole('form', { name: 'Redigir uma política' })).not.toBeInTheDocument()
  })

  it('shows an error loading the policies', async () => {
    const api = fakeApi({ [`GET ${BASE}`]: listOf(draftConversation()), '/assistant/policies': new ApiError(500, 'x', undefined, { code: 'X', detail: 'Erro.' }) })
    renderWithHost(<Harness />, { host: { ...client, api } })
    expect(await screen.findByRole('button', { name: /Tentar de novo/ })).toBeInTheDocument()
  })
})

describe('chat input', () => {
  it('says it can also do things, not only answer', async () => {
    renderWithHost(<Harness />, { host: { ...client, api: fakeApi({ [`GET ${BASE}`]: listOf() }) } })
    expect(await screen.findByPlaceholderText('Pergunte ou peça-me algo…')).toBeInTheDocument()
  })
})
