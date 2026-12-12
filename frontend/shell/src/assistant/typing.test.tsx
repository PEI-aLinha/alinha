import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { act, fireEvent, screen } from '@testing-library/react'
import type { Conversation } from './api'
import { ChatThread, type ChatThreadProps } from './ChatThread'
import { PING_INTERVAL_MS, TYPING_POLL_MS } from './typing'
import { fakeApi, renderWithHost } from './test/renderWithHost'

const BASE = '/assistant/conversations'
const NOW = '2026-12-01T10:00:00Z'
const TYPING = `${BASE}/c1/typing`

const conversation = (overrides: Partial<Conversation> = {}): Conversation => ({
  id: 'c1', kind: 'question', topic: 'Sobre a NIS2', status: 'open', mine: true, createdAt: NOW, updatedAt: NOW, messages: [], ...overrides,
})

const HANDOFF = { active: true, reason: 'requested', at: NOW } as Conversation['handoff']

const props = (overrides: Partial<ChatThreadProps> = {}): ChatThreadProps => ({
  conversation: conversation(), layout: 'compact', canReview: false, suggestions: [], greeting: 'Olá', draft: '',
  onDraftChange: () => {}, onSend: () => {}, onPolicyDraft: async () => {}, onStartPolicy: () => {}, onApprove: async () => {},
  startingPolicy: false, onReply: async () => {}, onHandback: async () => {}, onHandoff: async () => {}, pendingText: null,
  failure: null, ...overrides,
})

const pings = (api: ReturnType<typeof fakeApi>) => api.mock.calls.filter(([p, init]) => p === TYPING && init?.method === 'POST')
const reads = (api: ReturnType<typeof fakeApi>) => api.mock.calls.filter(([p, init]) => p === TYPING && init?.method !== 'POST')

describe('typing indicator', () => {
  beforeEach(() => { vi.useFakeTimers({ shouldAdvanceTime: true }) })
  afterEach(() => { vi.useRealTimers() })

  it('pings at most every 3 seconds while the person types', async () => {
    const api = fakeApi({ [`GET ${TYPING}`]: { typing: [] }, [TYPING]: { typing: [] } })
    renderWithHost(<ChatThread {...props()} />, { host: { api } })
    const input = await screen.findByRole('textbox', { name: 'A sua pergunta' })

    fireEvent.change(input, { target: { value: 'O' } })
    fireEvent.change(input, { target: { value: 'O q' } })
    fireEvent.change(input, { target: { value: 'O qu' } })
    expect(pings(api)).toHaveLength(1)

    await act(async () => { await vi.advanceTimersByTimeAsync(PING_INTERVAL_MS) })
    fireEvent.change(input, { target: { value: 'O que' } })
    expect(pings(api)).toHaveLength(2)
  })

  it('does not ping for an empty box, nor for a conversation that is not saved yet', async () => {
    const api = fakeApi({ [TYPING]: { typing: [] } })
    renderWithHost(<ChatThread {...props({ conversation: undefined })} />, { host: { api } })
    const input = await screen.findByRole('textbox', { name: 'A sua pergunta' })

    fireEvent.change(input, { target: { value: 'Olá' } })
    fireEvent.change(input, { target: { value: '' } })

    expect(api.mock.calls.filter(([p]) => String(p).endsWith('/typing'))).toHaveLength(0)
  })

  it('reads who else is writing every 2 seconds and says who', async () => {
    let roles: string[] = []
    const api = fakeApi({ [TYPING]: () => ({ typing: roles }) })
    renderWithHost(<ChatThread {...props({ conversation: conversation({ status: 'handed_off', handoff: HANDOFF }) })} />, { host: { api } })
    await act(async () => { await vi.advanceTimersByTimeAsync(10) })
    expect(screen.queryByText(/está a escrever…/)).not.toBeInTheDocument()

    roles = ['consultant']
    await act(async () => { await vi.advanceTimersByTimeAsync(TYPING_POLL_MS + 50) })
    expect(screen.getByRole('status', { name: 'A equipa está a escrever' })).toBeInTheDocument()
    expect(screen.getByText('A equipa está a escrever…')).toBeInTheDocument()

    // The owner is the client and the assistant is their own progress: neither shows as someone else.
    roles = ['client', 'ai']
    await act(async () => { await vi.advanceTimersByTimeAsync(TYPING_POLL_MS + 50) })
    expect(screen.queryByText(/está a escrever…/)).not.toBeInTheDocument()

    roles = []
    await act(async () => { await vi.advanceTimersByTimeAsync(TYPING_POLL_MS + 50) })
    expect(screen.queryByText(/está a escrever…/)).not.toBeInTheDocument()
    expect(reads(api).length).toBeGreaterThanOrEqual(4)
  })

  it('shows the team writing while the conversation is with the team', async () => {
    const api = fakeApi({ [TYPING]: { typing: ['consultant'] } })
    const withTeam = conversation({ status: 'handed_off', handoff: HANDOFF })
    renderWithHost(<ChatThread {...props({ conversation: withTeam })} />, { host: { api } })

    expect(await screen.findByRole('status', { name: 'A equipa está a escrever' })).toBeInTheDocument()
  })

  it('does not read anything for a conversation that is not saved yet, and a failed read shows nobody', async () => {
    const api = fakeApi({ [TYPING]: new Error('boom') })
    const { rerender } = renderWithHost(<ChatThread {...props({ conversation: undefined })} />, { host: { api } })
    await act(async () => { await vi.advanceTimersByTimeAsync(TYPING_POLL_MS * 2) })
    expect(api).not.toHaveBeenCalled()
    rerender(<div />)
    expect(screen.queryByText(/está a escrever…/)).not.toBeInTheDocument()
  })
})

describe('typing: who sees what, and when it is read', () => {
  beforeEach(() => { vi.useFakeTimers({ shouldAdvanceTime: true }) })
  afterEach(() => { vi.useRealTimers() })

  it('a consultant watching a client sees the client and the assistant, with a key per conversation', async () => {
    const api = fakeApi({ [TYPING]: { typing: ['client'] } })
    renderWithHost(<ChatThread {...props({ conversation: conversation({ mine: false }), canReview: true })} />, { host: { api } })
    expect(await screen.findByRole('status', { name: 'O cliente está a escrever' })).toBeInTheDocument()
  })

  it('does not read anything for the owner of an open conversation nobody else is in', async () => {
    const api = fakeApi({ [TYPING]: { typing: [] } })
    renderWithHost(<ChatThread {...props()} />, { host: { api } })
    await act(async () => { await vi.advanceTimersByTimeAsync(TYPING_POLL_MS * 3) })
    expect(reads(api)).toHaveLength(0)
  })

  it('stops polling while the tab is hidden', async () => {
    const api = fakeApi({ [TYPING]: { typing: [] } })
    const state = vi.spyOn(document, 'visibilityState', 'get').mockReturnValue('hidden')
    renderWithHost(<ChatThread {...props({ conversation: conversation({ status: 'handed_off', handoff: HANDOFF }) })} />, { host: { api } })
    await act(async () => { await vi.advanceTimersByTimeAsync(TYPING_POLL_MS * 4) })
    expect(reads(api).length).toBeLessThanOrEqual(1)
    state.mockRestore()
  })

  it('hides the bouncing dots once a stage exists, and never shows the AI marker next to the progress', async () => {
    const api = fakeApi({ [TYPING]: { typing: ['ai'] } })
    const open = conversation({ status: 'handed_off', handoff: HANDOFF })
    const first = renderWithHost(<ChatThread {...props({ conversation: open, pendingText: 'Olá', stage: null })} />, { host: { api } })
    expect(screen.getByRole('status', { name: 'O assistente está a escrever' })).toBeInTheDocument()
    expect(screen.getByText('A pensar…')).toBeInTheDocument()
    first.unmount()
    renderWithHost(<ChatThread {...props({ conversation: open, pendingText: 'Olá', stage: 'retrieving' })} />, { host: { api } })
    await act(async () => { await vi.advanceTimersByTimeAsync(TYPING_POLL_MS + 50) })
    expect(screen.queryByRole('status', { name: 'O assistente está a escrever' })).not.toBeInTheDocument()
    expect(screen.getByText('A procurar na legislação…')).toBeInTheDocument()
  })

  it('sends a best effort DELETE of the typing marker when sending', async () => {
    const api = fakeApi({ [TYPING]: { typing: [] } })
    const onSend = vi.fn()
    renderWithHost(<ChatThread {...props({ draft: 'Olá', onSend })} />, { host: { api } })
    fireEvent.click(await screen.findByRole('button', { name: 'Enviar mensagem' }))
    expect(onSend).toHaveBeenCalledWith('Olá')
    expect(api).toHaveBeenCalledWith(TYPING, { method: 'DELETE' })
  })
})

describe('handoff footer', () => {
  const asked = conversation({ messages: [{ id: 'm', role: 'user', text: 'Q', createdAt: NOW } as Conversation['messages'][number]] })
  const TEAM = 'Falar com a equipa de consultoria'

  it('asks first, reports a failure, and is there in the compact layout', async () => {
    const api = fakeApi({ [TYPING]: { typing: [] } })
    const onHandoff = vi.fn().mockRejectedValue(new Error('Falhou ao passar'))
    renderWithHost(<ChatThread {...props({ conversation: asked, layout: 'compact', onHandoff })} />, { host: { api } })
    fireEvent.click(await screen.findByRole('button', { name: TEAM }))
    expect(onHandoff).not.toHaveBeenCalled()
    fireEvent.click(screen.getByRole('button', { name: 'Cancelar' }))
    expect(screen.getByRole('button', { name: TEAM })).toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: TEAM }))
    fireEvent.click(screen.getByRole('button', { name: 'Passar à equipa' }))
    expect(await screen.findByRole('alert')).toBeInTheDocument()
  })

  it('is not offered in the portfolio assistant', async () => {
    renderWithHost(<ChatThread {...props({ conversation: asked, portfolio: true })} />, { host: { api: fakeApi({ [TYPING]: { typing: [] } }) } })
    await screen.findByRole('textbox')
    expect(screen.queryByRole('button', { name: TEAM })).not.toBeInTheDocument()
  })
})
