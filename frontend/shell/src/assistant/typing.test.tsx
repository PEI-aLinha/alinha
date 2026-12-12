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
    renderWithHost(<ChatThread {...props()} />, { host: { api } })
    await act(async () => { await vi.advanceTimersByTimeAsync(10) })
    expect(screen.queryByText(/está a escrever…/)).not.toBeInTheDocument()

    roles = ['consultant']
    await act(async () => { await vi.advanceTimersByTimeAsync(TYPING_POLL_MS + 50) })
    expect(screen.getByRole('status', { name: 'A equipa está a escrever' })).toBeInTheDocument()
    expect(screen.getByText('A equipa está a escrever…')).toBeInTheDocument()

    roles = ['client']
    await act(async () => { await vi.advanceTimersByTimeAsync(TYPING_POLL_MS + 50) })
    expect(screen.getByRole('status', { name: 'O cliente está a escrever' })).toBeInTheDocument()

    roles = ['ai']
    await act(async () => { await vi.advanceTimersByTimeAsync(TYPING_POLL_MS + 50) })
    expect(screen.getByRole('status', { name: 'O assistente está a escrever' })).toBeInTheDocument()

    roles = []
    await act(async () => { await vi.advanceTimersByTimeAsync(TYPING_POLL_MS + 50) })
    expect(screen.queryByText(/está a escrever…/)).not.toBeInTheDocument()
    expect(reads(api).length).toBeGreaterThanOrEqual(4)
  })

  it('shows the team writing while the conversation is with the team', async () => {
    const api = fakeApi({ [TYPING]: { typing: ['consultant'] } })
    const withTeam = conversation({ status: 'handed_off', handoff: { active: true, reason: 'requested', at: NOW } } as Partial<Conversation>)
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
