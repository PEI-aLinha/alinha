import { useState } from 'react'
import { describe, expect, it } from 'vitest'
import { fireEvent, screen, waitFor, within } from '@testing-library/react'
import { ApiError } from '@alinha/plugin-sdk'
import type { Conversation, Message } from './api'
import { fakeApi, renderWithHost } from './test/renderWithHost'
import { ChatWidget } from './ChatWidget'

const BASE = '/assistant/conversations'
const NOW = '2026-12-01T10:00:00Z'

function message(overrides: Partial<Message> = {}): Message {
  return {
    id: 'm1', role: 'user', text: 'Pergunta', sources: [], organizationSources: [], aiGenerated: false, notAnswered: false,
    heldForReview: false, edited: false, createdAt: NOW, ...overrides,
  }
}

function conversation(overrides: Partial<Conversation> = {}): Conversation {
  return {
    id: 'c1', kind: 'question', topic: 'Sobre a NIS2', status: 'open', mine: true, createdAt: NOW, updatedAt: NOW,
    messages: [], ...overrides,
  }
}

const listOf = (...conversations: Conversation[]) => ({ consultantEmail: 'ana@consultora.pt', conversations })

const reply = (id: string, question: string, overrides: Partial<Message> = {}) => conversation({
  id,
  messages: [
    message({ id: `${id}-q`, text: question }),
    message({ id: `${id}-a`, role: 'assistant', text: 'A NIS2 é uma diretiva europeia.', aiGenerated: true, sources: ['Diretiva (UE) 2022/2555, art. 21.º'], ...overrides }),
  ],
})

function Harness({ initiallyOpen = true }: { initiallyOpen?: boolean }) {
  const [open, setOpen] = useState(initiallyOpen)
  return (
    <>
      <button type="button" onClick={() => setOpen(true)}>Assistente IA</button>
      <ChatWidget open={open} onOpenChange={setOpen} />
    </>
  )
}

const bodyOf = (api: ReturnType<typeof fakeApi>, path: string) =>
  JSON.parse(api.mock.calls.find(([p, init]) => p === path && init?.body)?.[1]?.body as string)

/** Opens «Histórico», the list of conversations. */
async function openHistory() {
  await screen.findByRole('log', { name: 'Mensagens' }) // the composer takes the focus when the thread appears
  fireEvent.click(await screen.findByRole('button', { name: 'Histórico' }))
  return screen.findByRole('dialog', { name: 'Histórico de conversas' })
}
const entry = (history: HTMLElement, name: RegExp) => within(history).getByRole('button', { name })

const showSources = async () => fireEvent.click(await screen.findByRole('button', { name: /^\d+ fontes?$/ }))

describe('ChatWidget', () => {
  it('opens from the launcher, closes with the button and with Esc', async () => {
    renderWithHost(<Harness initiallyOpen={false} />, { host: { api: fakeApi({ [`GET ${BASE}`]: listOf() }) } })
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: 'Assistente IA' }))
    expect(await screen.findByText('Olá, Rui. Em que posso ajudar?')).toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: 'Fechar assistente' }))
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: 'Assistente IA' }))
    await screen.findByRole('dialog', { name: 'Assistente da aLinha' })
    fireEvent.keyDown(document, { key: 'Escape' })
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
  })

  it('does not fetch the conversations while the panel is closed', async () => {
    const api = fakeApi({ [`GET ${BASE}`]: listOf() })
    renderWithHost(<Harness initiallyOpen={false} />, { host: { api } })
    await new Promise((resolve) => setTimeout(resolve, 0))
    expect(api).not.toHaveBeenCalled()

    fireEvent.click(screen.getByRole('button', { name: 'Assistente IA' }))

    await waitFor(() => expect(api).toHaveBeenCalledWith(BASE, expect.anything()))
  })

  it.each([
    ['the open conversation', [conversation()], '/org/acme/assistant/c1'],
    ['a new one', [], '/org/acme/assistant'],
  ])('expands into the page, on %s', async (_, conversations, expected) => {
    const { router } = renderWithHost(<Harness />, { host: { api: fakeApi({ [`GET ${BASE}`]: listOf(...conversations) }) } })
    await screen.findByRole('textbox', { name: 'A sua pergunta' })

    fireEvent.click(screen.getByRole('button', { name: 'Abrir o assistente em página inteira' }))

    await waitFor(() => expect(router.state.location.pathname).toBe(expected))
    expect(screen.queryByRole('dialog', { name: 'Assistente da aLinha' })).not.toBeInTheDocument()
  })

  it('keeps the panel open when Esc only closes the history', async () => {
    renderWithHost(<Harness />, { host: { api: fakeApi({ [`GET ${BASE}`]: listOf(conversation()) }) } })
    const history = await openHistory()

    fireEvent.keyDown(history, { key: 'Escape' })

    await waitFor(() => expect(screen.queryByRole('dialog', { name: 'Histórico de conversas' })).not.toBeInTheDocument())
    expect(screen.getByRole('dialog', { name: 'Assistente da aLinha' })).toBeInTheDocument()
  })

  it('sends a question: shows it at once, then the AI reply with its badge and sources', async () => {
    let answer: (value: Conversation) => void = () => {}
    const api = fakeApi({
      [`GET ${BASE}`]: listOf(),
      [`POST ${BASE}/c9/messages`]: () => new Promise((resolve) => { answer = resolve }),
      [`POST ${BASE}`]: conversation({ id: 'c9', topic: null }),
    })
    renderWithHost(<Harness />, { host: { api } })

    const input = await screen.findByRole('textbox', { name: 'A sua pergunta' })
    fireEvent.change(input, { target: { value: 'O que é a NIS2?' } })
    expect(screen.getByText('15/1000')).toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: 'Enviar mensagem' }))

    await waitFor(() => expect(api).toHaveBeenCalledWith(`${BASE}/c9/messages`, expect.anything()))
    expect(screen.getByRole('status', { name: 'O assistente está a escrever' })).toBeInTheDocument()
    expect(within(screen.getByRole('log', { name: 'Mensagens' })).getByText('O que é a NIS2?')).toBeInTheDocument()
    expect(screen.getByRole('textbox', { name: 'A sua pergunta' })).toHaveValue('')
    expect(bodyOf(api, BASE)).toEqual({ kind: 'question' })
    await waitFor(() => expect(api).toHaveBeenCalledWith(`${BASE}/c9/messages`, expect.anything()))
    expect(bodyOf(api, `${BASE}/c9/messages`)).toEqual({ text: 'O que é a NIS2?', page: { route: 'dashboard' } })
    const init = api.mock.calls.find(([p]) => p === `${BASE}/c9/messages`)?.[1] as RequestInit
    expect(init.headers).toEqual({ 'Content-Type': 'application/json' })

    answer(reply('c9', 'O que é a NIS2?'))

    const article = await screen.findByRole('article', { name: 'Resposta do assistente' })
    expect(screen.getByText(/Respostas geradas por IA, podem ter erros\./)).toBeInTheDocument()
    await showSources()
    expect(within(article).getByRole('list', { name: 'Fontes da resposta' })).toHaveTextContent('art. 21.º')
    expect(screen.queryByRole('status', { name: 'O assistente está a escrever' })).not.toBeInTheDocument()
  })

  it('shows the organization data a reply used apart from the legislation', async () => {
    const used = reply('c1', 'Que riscos tenho?', { organizationSources: [{ id: 'org:risks', label: 'Riscos' }] })
    renderWithHost(<Harness />, { host: { api: fakeApi({ [`GET ${BASE}`]: listOf(used) }) } })

    await showSources()
    const sources = screen.getByRole('list', { name: 'Fontes da resposta' })
    const items = within(sources).getAllByRole('listitem')
    expect(items[0]).toHaveTextContent('art. 21.º')
    expect(items[1]).toHaveTextContent('Dados da organização: Riscos')
    expect(items[1]).toHaveAttribute('data-kind', 'organization')
  })

  it('shows organization citations in the reply by their label, legislation citations as they are', async () => {
    const used = reply('c1', 'Que riscos tenho?', {
      text: 'Tem dois riscos altos [org:risks] e um ativo [org:assets], segundo a lei [Diretiva (UE) 2022/2555, art. 21.º].',
      organizationSources: [{ id: 'org:risks', label: 'Riscos' }],
    })
    renderWithHost(<Harness />, { host: { api: fakeApi({ [`GET ${BASE}`]: listOf(used) }) } })

    const article = await screen.findByRole('article', { name: 'Resposta do assistente' })
    // The organization's data is listed under «fontes», never as a bracket in the sentence; the law stays cited.
    expect(article).toHaveTextContent(
      'Tem dois riscos altos e um ativo, segundo a lei [Diretiva (UE) 2022/2555, art. 21.º].',
    )
    expect(article).not.toHaveTextContent('[org:')
    expect(article).not.toHaveTextContent('[Dados da organização')
  })

  it('puts the question of the open conversation in the e-mail to the consultant', async () => {
    const api = fakeApi({ [`GET ${BASE}`]: listOf(reply('c1', 'Pergunta difícil', { notAnswered: true }), reply('c2', 'Outra')) })
    renderWithHost(<Harness />, { host: { api, can: (_r: string, action?: string) => action !== 'review' } })
    const href = () => screen.getByRole('link', { name: 'Falar com a equipa de consultoria' }).getAttribute('href')

    await screen.findByRole('link', { name: 'Falar com a equipa de consultoria' })
    expect(href()).toContain(encodeURIComponent('Pergunta difícil'))

    fireEvent.click(within(await openHistory()).getAllByRole('button', { name: /^Sobre a NIS2/ })[1])
    expect(href()).toContain(encodeURIComponent('Outra'))
  })

  it('a reply held for review shows the notice, not the AI text', async () => {
    const held = conversation({
      status: 'awaiting_review',
      messages: [
        message({ text: 'Que coimas posso ter?' }),
        message({ id: 'm2', role: 'assistant', text: 'Texto retido', aiGenerated: true, heldForReview: true }),
        message({ id: 'm3', role: 'notice', text: 'A resposta vai ser revista pela equipa de consultoria antes de lhe chegar.' }),
      ],
    })
    renderWithHost(<Harness />, { host: { api: fakeApi({ [`GET ${BASE}`]: listOf(held) }), can: (_, action) => action !== 'review' } })

    expect(await screen.findByText('Em revisão')).toBeInTheDocument()
    expect(screen.getByText(/vai ser revista pela equipa de consultoria/)).toBeInTheDocument()
    expect(screen.queryByText('Texto retido')).not.toBeInTheDocument()
  })

  it('suggests the guided policy draft to a client, not to a consultant', async () => {
    const asClient = { user: { id: 'u1', name: 'Rui', roles: ['responsible'] }, can: (_r: string, action?: string) => action !== 'review' }
    const { unmount } = renderWithHost(<Harness />, { host: { ...asClient, api: fakeApi({ [`GET ${BASE}`]: listOf() }) } })
    expect(await screen.findByRole('button', { name: 'Redigir uma política' })).toBeInTheDocument()
    unmount()
    renderWithHost(<Harness />, { host: { api: fakeApi({ [`GET ${BASE}`]: listOf() }) } })
    await screen.findByRole('button', { name: 'Resume a situação deste cliente' })
    expect(screen.queryByRole('button', { name: 'Redigir uma política' })).not.toBeInTheDocument()
  })

  it('shows the consultant suggestions to whoever can review', async () => {
    renderWithHost(<Harness />, { host: { api: fakeApi({ [`GET ${BASE}`]: listOf() }) } })
    expect(await screen.findByRole('button', { name: 'Que lacunas têm prioridade?' })).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Há conversas à espera de revisão?' })).toBeInTheDocument()
  })

  it('a consultant edits the held reply and approves it', async () => {
    const client = conversation({
      mine: false, status: 'awaiting_review',
      messages: [
        message({ text: 'Que coimas posso ter?' }),
        message({ id: 'm2', role: 'assistant', text: 'Até 10 milhões de euros.', aiGenerated: true, heldForReview: true }),
      ],
    })
    const api = fakeApi({
      [`GET ${BASE}`]: listOf(client),
      [`POST ${BASE}/c1/review`]: { ...client, status: 'reviewed' },
    })
    renderWithHost(<Harness />, { host: { api } })

    expect(await screen.findByText('Conversa de um cliente.')).toBeInTheDocument()
    expect(screen.queryByRole('textbox', { name: 'A sua pergunta' })).not.toBeInTheDocument()
    const held = screen.getByRole('textbox', { name: 'Resposta a enviar ao cliente' })
    expect(held).toHaveValue('Até 10 milhões de euros.')
    fireEvent.change(held, { target: { value: 'Até 10 milhões de euros ou 2% do volume de negócios.' } })
    fireEvent.change(screen.getByRole('textbox', { name: /Mensagem para o cliente/ }), { target: { value: 'Revi os valores.' } })
    fireEvent.click(screen.getByRole('button', { name: 'Aprovar e enviar ao cliente' }))

    await waitFor(() => expect(api).toHaveBeenCalledWith(`${BASE}/c1/review`, expect.anything()))
    expect(bodyOf(api, `${BASE}/c1/review`)).toEqual({ editedText: 'Até 10 milhões de euros ou 2% do volume de negócios.', message: 'Revi os valores.' })
    expect(within(await openHistory()).getByText('Revista')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Aprovar e enviar ao cliente' })).not.toBeInTheDocument()
  })

  it('approving without changes sends no edited text', async () => {
    const client = conversation({
      mine: false, status: 'awaiting_review',
      messages: [message({ id: 'm2', role: 'assistant', text: 'Resposta', aiGenerated: true, heldForReview: true })],
    })
    const api = fakeApi({ [`GET ${BASE}`]: listOf(client), [`POST ${BASE}/c1/review`]: { ...client, status: 'reviewed' } })
    renderWithHost(<Harness />, { host: { api } })

    fireEvent.click(await screen.findByRole('button', { name: 'Aprovar e enviar ao cliente' }))

    await waitFor(() => expect(api).toHaveBeenCalledWith(`${BASE}/c1/review`, expect.anything()))
    expect(bodyOf(api, `${BASE}/c1/review`)).toEqual({})
  })

  it('when the AI is unavailable, says so and keeps the typed text', async () => {
    const api = fakeApi({
      [`GET ${BASE}`]: listOf(conversation()),
      [`POST ${BASE}/c1/messages`]: new ApiError(503, `${BASE}/c1/messages`, undefined, { code: 'AI_UNAVAILABLE', detail: 'IA em baixo' }),
    })
    renderWithHost(<Harness />, { host: { api } })

    const input = await screen.findByRole('textbox', { name: 'A sua pergunta' })
    fireEvent.change(input, { target: { value: 'Quais são os prazos?' } })
    fireEvent.keyDown(input, { key: 'Enter' })

    expect(await screen.findByText('O assistente não está disponível neste momento', { exact: false })).toHaveAttribute('role', 'alert')
    expect(screen.getByRole('textbox', { name: 'A sua pergunta' })).toHaveValue('Quais são os prazos?')
  })

  it('other failures use the platform message and keep the text', async () => {
    const api = fakeApi({
      [`GET ${BASE}`]: listOf(conversation()),
      [`POST ${BASE}/c1/messages`]: new ApiError(400, `${BASE}/c1/messages`, undefined, { code: 'X', detail: 'Pergunta demasiado longa.' }),
    })
    renderWithHost(<Harness />, { host: { api } })

    const input = await screen.findByRole('textbox', { name: 'A sua pergunta' })
    fireEvent.change(input, { target: { value: 'Olá' } })
    fireEvent.click(screen.getByRole('button', { name: 'Enviar mensagem' }))

    expect(await screen.findByText('Pergunta demasiado longa.', { exact: false })).toHaveAttribute('role', 'alert')
    expect(input).toHaveValue('Olá')
  })

  it('?chat=<id> opens the assistant on that conversation', async () => {
    const api = fakeApi({ [`GET ${BASE}`]: listOf(conversation(), conversation({ id: 'c2', topic: 'Roadmap' })) })
    renderWithHost(<Harness initiallyOpen={false} />, { host: { api }, url: '/org/acme/dashboard?chat=c2' })

    await screen.findByRole('dialog', { name: 'Assistente da aLinha' })
    await waitFor(async () => expect(screen.queryByRole('status', { name: 'A carregar as conversas…' })).not.toBeInTheDocument())
    expect(entry(await openHistory(), /^Roadmap/)).toHaveAttribute('aria-current', 'true')
  })

  it('?chat=<id> refetches a stale list and opens a conversation it did not have yet', async () => {
    let calls = 0
    const api = fakeApi({
      [`GET ${BASE}`]: () => (++calls === 1 ? listOf(conversation()) : listOf(conversation(), conversation({ id: 'c2', topic: 'Roadmap', messages: [message({ text: 'E o roadmap?' })] }))),
    })
    const { router } = renderWithHost(<Harness />, { host: { api } })
    await screen.findByRole('textbox', { name: 'A sua pergunta' })

    await router.navigate('/org/acme/dashboard?chat=c2')

    await screen.findByRole('dialog', { name: 'Assistente da aLinha' })
    // The panel was already open on the cached list: wait for the linked conversation itself, which comes with the refetch.
    expect(await screen.findByText('E o roadmap?')).toBeInTheDocument()
    expect(entry(await openHistory(), /^Roadmap/)).toHaveAttribute('aria-current', 'true')
  })

  it('?chat=<id> shows the reviewed reply, not the cached awaiting one', async () => {
    const waiting = conversation({ id: 'c2', topic: 'Roadmap', status: 'awaiting_review', messages: [message(), message({ id: 'n', role: 'notice', text: 'A aguardar revisão.', heldForReview: true })] })
    const reviewed = reply('c2', 'Pergunta', { text: 'Resposta aprovada.' })
    let calls = 0
    const api = fakeApi({ [`GET ${BASE}`]: () => (++calls === 1 ? listOf(waiting) : listOf({ ...reviewed, topic: 'Roadmap', status: 'reviewed' })) })
    const { router } = renderWithHost(<Harness />, { host: { api } })
    await screen.findByText('A aguardar revisão.')

    await router.navigate('/org/acme/dashboard?chat=c2')

    expect(await screen.findByText('Resposta aprovada.')).toBeInTheDocument()
    expect(screen.queryByText('A aguardar revisão.')).not.toBeInTheDocument()
  })

  it('?chat=<id> of a conversation that no longer exists says so', async () => {
    const api = fakeApi({ [`GET ${BASE}`]: listOf(conversation()) })
    renderWithHost(<Harness initiallyOpen={false} />, { host: { api }, url: '/org/acme/dashboard?chat=gone' })

    expect(await screen.findByText('Esta conversa já não existe.')).toBeInTheDocument()
  })

  it('asks for confirmation before deleting, and cancelling keeps the conversation', async () => {
    const api = fakeApi({ [`GET ${BASE}`]: listOf(conversation()) })
    renderWithHost(<Harness />, { host: { api } })

    await openHistory()
    fireEvent.click(await screen.findByRole('button', { name: 'Apagar a conversa Sobre a NIS2' }))
    fireEvent.click(screen.getByRole('button', { name: 'Cancelar' }))

    expect(screen.getByRole('button', { name: /^Sobre a NIS2/ })).toBeInTheDocument()
    expect(api).not.toHaveBeenCalledWith(`${BASE}/c1`, { method: 'DELETE' })
  })

  it('starts a new conversation, renames and deletes one', async () => {
    const api = fakeApi({
      [`GET ${BASE}`]: listOf(conversation(), conversation({ id: 'c2', topic: 'Roadmap' })),
      [`PATCH ${BASE}/c1`]: conversation({ topic: 'Coimas' }),
      [`DELETE ${BASE}/c1`]: undefined,
    })
    renderWithHost(<Harness />, { host: { api } })

    await openHistory()
    fireEvent.click(await screen.findByRole('button', { name: 'Mudar o nome da conversa Sobre a NIS2' }))
    const name = screen.getByRole('textbox', { name: 'Nome da conversa' })
    fireEvent.change(name, { target: { value: 'Coimas' } })
    fireEvent.keyDown(name, { key: 'Enter' })
    expect(await screen.findByRole('button', { name: /^Coimas/ })).toBeInTheDocument()
    expect(bodyOf(api, `${BASE}/c1`)).toEqual({ topic: 'Coimas' })

    fireEvent.click(screen.getByRole('button', { name: 'Apagar a conversa Coimas' }))
    fireEvent.click(screen.getByRole('button', { name: 'Confirmar apagar' }))
    await waitFor(() => expect(screen.queryByRole('button', { name: /^Coimas/ })).not.toBeInTheDocument())
    expect(api).toHaveBeenCalledWith(`${BASE}/c1`, { method: 'DELETE' })

    fireEvent.click(screen.getByRole('button', { name: 'Nova conversa' }))
    expect(within(screen.getByRole('dialog', { name: 'Assistente da aLinha' })).queryByRole('article')).not.toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Resume a situação deste cliente' })).toBeInTheDocument()
  })

  it('explains when the conversations cannot be loaded', async () => {
    renderWithHost(<Harness />, { host: { api: fakeApi({ [`GET ${BASE}`]: new ApiError(500, BASE) }) } })
    expect(await screen.findByRole('button', { name: /Tentar de novo/ })).toBeInTheDocument()
  })
})
