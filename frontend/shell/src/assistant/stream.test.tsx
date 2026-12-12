import { useState } from 'react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { fireEvent, screen, waitFor, within } from '@testing-library/react'
import { ApiError } from '@alinha/plugin-sdk'
import type { Conversation } from './api'
import { ChatWidget } from './ChatWidget'
import { parseEvents, streamContinue, streamMessage, StreamUnavailableError, type Stage } from './stream'
import { fakeApi, renderWithHost } from './test/renderWithHost'

const BASE = '/assistant/conversations'
const NOW = '2026-12-01T10:00:00Z'

const answered = (id: string): Conversation => ({
  id, kind: 'question', topic: 'Sobre a NIS2', status: 'open', mine: true, createdAt: NOW, updatedAt: NOW,
  messages: [
    { id: 'q', role: 'user', text: 'O que é a NIS2?', sources: [], organizationSources: [], aiGenerated: false, notAnswered: false, heldForReview: false, edited: false, createdAt: NOW },
    { id: 'a', role: 'assistant', text: 'Uma diretiva europeia.', sources: ['Diretiva (UE) 2022/2555, art. 21.º'], organizationSources: [], aiGenerated: true, notAnswered: false, heldForReview: false, edited: false, createdAt: NOW },
  ],
})

const sse = (event: string, data: unknown) => `event: ${event}\ndata: ${JSON.stringify(data)}\n\n`

/** A fetch answering with a stream the test pushes into, chunk by chunk. */
function controlledStream() {
  const encoder = new TextEncoder()
  let controller!: ReadableStreamDefaultController<Uint8Array>
  const body = new ReadableStream<Uint8Array>({ start: (c) => { controller = c } })
  return {
    response: () => new Response(body, { status: 200, headers: { 'Content-Type': 'text/event-stream' } }),
    push: (text: string) => controller.enqueue(encoder.encode(text)),
    close: () => controller.close(),
  }
}

function textStream(text: string, status = 200, type = 'text/event-stream') {
  return new Response(text, { status, headers: { 'Content-Type': type } })
}

describe('parseEvents', () => {
  it('splits events, keeps an unfinished one, and ignores comments', () => {
    const { events, rest } = parseEvents(': keep-alive\n\nevent: status\ndata: {"stage":"drafting"}\n\nevent: message\ndata: {"a"')
    expect(events).toEqual([{ event: 'status', data: '{"stage":"drafting"}' }])
    expect(rest).toBe('event: message\ndata: {"a"')
  })

  it('reads CRLF and joins several data lines', () => {
    expect(parseEvents('event: x\r\ndata: 1\r\ndata: 2\r\n\r\n').events).toEqual([{ event: 'x', data: '1\n2' }])
  })
})

describe('streamMessage', () => {
  const options = (fetchFn: typeof fetch, onStage: (s: Stage) => void = () => {}) => ({
    tenantId: 't1', conversationId: 'c1', body: { text: 'Olá' }, onStage, fetchFn,
  })

  it('posts with the session, the organization and the stream Accept, and returns the final message', async () => {
    const stages: Stage[] = []
    const fetchFn = vi.fn(async () => textStream(
      sse('status', { stage: 'retrieving' }) + sse('status', { stage: 'drafting' }) + sse('status', { stage: 'verifying' }) + sse('message', answered('c1')),
    ))

    const result = await streamMessage(options(fetchFn as unknown as typeof fetch, (s) => stages.push(s)))

    expect(result).toEqual(answered('c1'))
    expect(stages).toEqual(['retrieving', 'drafting', 'verifying'])
    const [url, init] = fetchFn.mock.calls[0] as unknown as [string, RequestInit]
    expect(url).toBe('/api/assistant/conversations/c1/messages/stream')
    expect(init.method).toBe('POST')
    expect(init.credentials).toBe('include')
    const headers = init.headers as Headers
    expect(headers.get('X-Alinha-Tenant')).toBe('t1')
    expect(headers.get('Accept')).toContain('text/event-stream')
    expect(JSON.parse(init.body as string)).toEqual({ text: 'Olá' })
  })

  it('reports the tool being consulted with the label the core sends', async () => {
    const stages: Stage[] = []
    const fetchFn = (async () => textStream(
      sse('status', { stage: 'consulting', label: 'A consultar: Ativos' }) + sse('status', { stage: 'consulting' }) + sse('message', answered('c1')),
    )) as typeof fetch

    await streamMessage(options(fetchFn, (s) => stages.push(s)))

    expect(stages).toEqual([{ consulting: 'A consultar: Ativos' }])
  })

  it('keeps the step of a tool run, and drops a step that is not a positive integer', async () => {
    const stages: Stage[] = []
    const fetchFn = vi.fn(async () => textStream(
      sse('status', { stage: 'consulting', label: 'A ver os seus riscos mais altos…', step: 2 }) +
      sse('status', { stage: 'consulting', label: 'A confirmar os controlos em lacuna…', step: 'x' }) +
      sse('message', answered('c1')),
    ))

    await streamMessage({ tenantId: 't1', conversationId: 'c1', body: { text: 'Olá' }, onStage: (s) => stages.push(s), fetchFn })

    expect(stages).toEqual([
      { consulting: 'A ver os seus riscos mais altos…', step: 2 },
      { consulting: 'A confirmar os controlos em lacuna…' },
    ])
  })

  it('reads events split across chunks', async () => {
    const stream = controlledStream()
    const stages: Stage[] = []
    const result = streamMessage(options((async () => stream.response()) as typeof fetch, (s) => stages.push(s)))
    const text = sse('status', { stage: 'drafting' }) + sse('message', answered('c1'))
    stream.push(text.slice(0, 20))
    stream.push(text.slice(20))
    stream.close()
    expect((await result).id).toBe('c1')
    expect(stages).toEqual(['drafting'])
  })

  it('turns an error event into the ApiError of the problem', async () => {
    const problem = { status: 503, code: 'AI_UNAVAILABLE', title: 'Service Unavailable', detail: 'Indisponível' }
    const fetchFn = (async () => textStream(sse('status', { stage: 'retrieving' }) + sse('error', problem))) as typeof fetch

    const error = await streamMessage(options(fetchFn)).catch((e: unknown) => e)

    expect(error).toBeInstanceOf(ApiError)
    expect((error as ApiError).status).toBe(503)
    expect((error as ApiError).problem?.code).toBe('AI_UNAVAILABLE')
  })

  it('is unavailable (so the plain endpoint is used) on a network failure, a refusal or a foreign body', async () => {
    const network = (async () => { throw new TypeError('offline') }) as typeof fetch
    await expect(streamMessage(options(network))).rejects.toBeInstanceOf(StreamUnavailableError)
    const refused = (async () => textStream('{}', 403, 'application/problem+json')) as typeof fetch
    await expect(streamMessage(options(refused))).rejects.toBeInstanceOf(StreamUnavailableError)
    const html = (async () => textStream('<html>', 200, 'text/html')) as typeof fetch
    await expect(streamMessage(options(html))).rejects.toBeInstanceOf(StreamUnavailableError)
    const empty = (async () => textStream('')) as typeof fetch
    await expect(streamMessage(options(empty))).rejects.toBeInstanceOf(StreamUnavailableError)
  })

  it('does not fall back once an event arrived: a stream that dies is a failure', async () => {
    const fetchFn = (async () => textStream(sse('status', { stage: 'retrieving' }))) as typeof fetch
    const error = await streamMessage(options(fetchFn)).catch((e: unknown) => e)
    expect(error).toBeInstanceOf(Error)
    expect(error).not.toBeInstanceOf(StreamUnavailableError)
  })
})

function Harness() {
  const [open, setOpen] = useState(true)
  return <ChatWidget open={open} onOpenChange={setOpen} />
}

describe('ChatWidget with the message stream', () => {
  afterEach(() => vi.unstubAllGlobals())

  const ask = async (api: ReturnType<typeof fakeApi>) => {
    renderWithHost(<Harness />, { host: { api } })
    fireEvent.change(await screen.findByRole('textbox', { name: 'A sua pergunta' }), { target: { value: 'O que é a NIS2?' } })
    fireEvent.click(screen.getByRole('button', { name: 'Enviar mensagem' }))
  }

  const routes = (extra: Record<string, unknown> = {}) => fakeApi({
    [`GET ${BASE}`]: { conversations: [answered('c9')].map((c) => ({ ...c, messages: [] })) },
    ...extra,
  })

  it('shows the status line under the pending question, then replaces it with the validated reply', async () => {
    const stream = controlledStream()
    const fetchFn = vi.fn(async () => stream.response())
    vi.stubGlobal('fetch', fetchFn)
    const api = routes()

    await ask(api)
    await waitFor(() => expect(fetchFn).toHaveBeenCalled())
    stream.push(sse('status', { stage: 'retrieving' }))
    expect(await screen.findByText('A procurar na legislação…')).toBeInTheDocument()
    stream.push(sse('status', { stage: 'drafting' }))
    expect(await screen.findByText('A redigir a resposta…')).toBeInTheDocument()
    stream.push(sse('status', { stage: 'consulting', label: 'A consultar: Ativos' }))
    expect((await screen.findByText('A consultar: Ativos')).closest('p')).toHaveAttribute('aria-live', 'polite')
    stream.push(sse('status', { stage: 'verifying' }))
    expect(await screen.findByText('A verificar as fontes…')).toBeInTheDocument()
    expect(screen.queryByRole('article', { name: 'Resposta do assistente' })).not.toBeInTheDocument()

    stream.push(sse('message', answered('c9')))
    stream.close()

    const article = await screen.findByRole('article', { name: 'Resposta do assistente' })
    expect(within(article).getByText('Uma diretiva europeia.')).toBeInTheDocument()
    expect(screen.queryByText('A verificar as fontes…')).not.toBeInTheDocument()
    // The plain endpoint was not used.
    expect(api).not.toHaveBeenCalledWith(`${BASE}/c9/messages`, expect.anything())
  })

  it('ticks the steps already done and shimmers only the one in progress', async () => {
    const stream = controlledStream()
    vi.stubGlobal('fetch', vi.fn(async () => stream.response()))

    await ask(routes())
    stream.push(sse('status', { stage: 'consulting', label: 'A ver os seus riscos mais altos…', step: 1 }))
    stream.push(sse('status', { stage: 'consulting', label: 'A confirmar os controlos em lacuna…', step: 2 }))

    const active = await screen.findByText('A confirmar os controlos em lacuna…')
    expect(active).toHaveClass('shimmer-text')
    expect(active.closest('p')).toHaveAttribute('aria-live', 'polite')
    const done = within(screen.getByRole('list', { name: 'Passos concluídos' }))
    expect(done.getByText('A ver os seus riscos mais altos…')).not.toHaveClass('shimmer-text')
    // Only the step in progress is a live region: the ticked ones are not announced again.
    expect(screen.getByRole('list', { name: 'Passos concluídos' })).not.toHaveAttribute('aria-live')

    stream.push(sse('status', { stage: 'verifying' }))
    expect(await screen.findByText('A verificar as fontes…')).toHaveClass('shimmer-text')
    expect(within(screen.getByRole('list', { name: 'Passos concluídos' })).getAllByRole('listitem')).toHaveLength(2)
    stream.push(sse('message', answered('c9')))
    stream.close()
    await screen.findByRole('article', { name: 'Resposta do assistente' })
    expect(screen.queryByRole('list', { name: 'Passos concluídos' })).not.toBeInTheDocument()
  })

  it('falls back to the plain endpoint when the stream fails before any event', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => { throw new TypeError('offline') }))
    const api = routes({ [`POST ${BASE}/c9/messages`]: answered('c9') })

    await ask(api)

    expect(await screen.findByRole('article', { name: 'Resposta do assistente' })).toBeInTheDocument()
    expect(api).toHaveBeenCalledWith(`${BASE}/c9/messages`, expect.anything())
  })

  it('shows the unavailable notice for an error event and keeps what was typed', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => textStream(
      sse('status', { stage: 'retrieving' }) + sse('error', { status: 503, code: 'AI_UNAVAILABLE' }),
    )))
    const api = routes()

    await ask(api)

    expect(await screen.findByText(/O assistente não está disponível neste momento/)).toBeInTheDocument()
    expect(screen.getByRole('textbox', { name: 'A sua pergunta' })).toHaveValue('O que é a NIS2?')
    expect(api).not.toHaveBeenCalledWith(`${BASE}/c9/messages`, expect.anything())
  })
})

describe('streamContinue', () => {
  it('posts to the card\'s continue stream with the id of the record and nothing else, and reads the same events', async () => {
    const stages: Stage[] = []
    const fetchFn = vi.fn(async () => textStream(
      sse('status', { stage: 'drafting' }) + sse('status', { stage: 'consulting', label: 'A consultar: Ativos' }) + sse('message', answered('c1')),
    ))

    const result = await streamContinue({
      tenantId: 't1', conversationId: 'c1', actionId: 'a1', recordId: 'r1', onStage: (s) => stages.push(s), fetchFn: fetchFn as unknown as typeof fetch,
    })

    expect(result).toEqual(answered('c1'))
    expect(stages).toEqual(['drafting', { consulting: 'A consultar: Ativos' }])
    const [url, init] = fetchFn.mock.calls[0] as unknown as [string, RequestInit]
    expect(url).toBe('/api/assistant/conversations/c1/actions/a1/continue/stream')
    expect(JSON.parse(init.body as string)).toEqual({ recordId: 'r1' })
    expect((init.headers as Headers).get('X-Alinha-Tenant')).toBe('t1')
  })
})

describe('ChatWidget after a confirmed card', () => {
  afterEach(() => vi.unstubAllGlobals())

  const NEW_ID = '7d1c0c8e-1111-4a43-9f55-0d4f6f1b2c11'
  const card = {
    id: 'a1', actionId: 'create-asset', kind: 'write' as const, title: 'Registar um ativo', summary: 'Registar o ativo «SRV09».',
    params: { name: 'SRV09' }, personalParams: [], route: null, resultRoute: 'assets', details: [{ label: 'Nome', value: 'SRV09' }],
    personalFields: [], fields: [], canContinue: true, state: 'pending' as const,
    request: { method: 'POST' as const, path: '/risk-assets/assets', body: { name: 'SRV09' } },
  }
  const withCard = (): Conversation => {
    const base = answered('c9')
    return { ...base, messages: [base.messages[0], { ...base.messages[1], text: 'Proponho registar o SRV09.', sources: [], proposedActions: [card] }] }
  }
  const continued = (): Conversation => {
    const base = withCard()
    return {
      ...base,
      messages: [
        base.messages[0],
        { ...base.messages[1], proposedActions: [{ ...card, state: 'executed' as const, canContinue: false }] },
        { ...base.messages[1], id: 'a2', text: 'Registei o SRV09.', sources: [], proposedActions: [] },
      ],
    }
  }

  it('shows the assistant going on as a normal reply, with its progress, in the same thread', async () => {
    const stream = controlledStream()
    const fetchFn = vi.fn(async () => stream.response())
    vi.stubGlobal('fetch', fetchFn)
    const api = fakeApi({
      [`GET ${BASE}`]: { conversations: [withCard()] },
      'POST /risk-assets/assets': { id: NEW_ID },
      [`POST ${BASE}/c9/actions/a1/result`]: { ...withCard(), messages: continued().messages.slice(0, 2) },
    })
    renderWithHost(<Harness />, { host: { api } })

    fireEvent.click(await screen.findByRole('button', { name: /Confirmar: Registar um ativo/ }))

    await waitFor(() => expect(fetchFn).toHaveBeenCalled())
    const [url, init] = fetchFn.mock.calls[0] as unknown as [string, RequestInit]
    expect(url).toBe(`/api${BASE}/c9/actions/a1/continue/stream`)
    expect(JSON.parse(init.body as string)).toEqual({ recordId: NEW_ID })
    stream.push(sse('status', { stage: 'consulting', label: 'A consultar: Ativos' }))
    expect((await screen.findByText('A consultar: Ativos')).closest('p')).toHaveAttribute('aria-live', 'polite')
    // No bubble of the person's: nothing of theirs was sent.
    expect(screen.queryByText('Confirmei')).not.toBeInTheDocument()

    stream.push(sse('message', continued()))
    stream.close()

    expect(await screen.findByText('Registei o SRV09.')).toBeInTheDocument()
    expect(screen.queryByText('A consultar: Ativos')).not.toBeInTheDocument()
  })

  it('says so plainly when it cannot go on, and leaves the done card as it is', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => textStream(sse('error', { status: 503, code: 'AI_UNAVAILABLE' }))))
    const api = fakeApi({
      [`GET ${BASE}`]: { conversations: [withCard()] },
      'POST /risk-assets/assets': { id: NEW_ID },
      [`POST ${BASE}/c9/actions/a1/result`]: { ...withCard() },
    })
    renderWithHost(<Harness />, { host: { api } })

    fireEvent.click(await screen.findByRole('button', { name: /Confirmar: Registar um ativo/ }))

    expect(await screen.findByText(/não conseguiu continuar/)).toBeInTheDocument()
    expect(screen.getByText('Feito')).toBeInTheDocument()
  })
})
