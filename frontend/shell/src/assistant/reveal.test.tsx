import { afterEach, describe, expect, it, vi } from 'vitest'
import { renderHook } from '@testing-library/react'
import type { Conversation, Message } from './api'
import { MAX_REVEAL_CHARS, useFreshReplies } from './reveal'

const NOW = '2026-12-01T10:00:00Z'
const msg = (id: string, role: Message['role'] = 'assistant', text = 'Resposta'): Message => ({ id, role, text, createdAt: NOW } as Message)
const conv = (id: string, messages: Message[]): Conversation => ({ id, kind: 'question', topic: null, status: 'open', mine: true, createdAt: NOW, updatedAt: NOW, messages })

afterEach(() => vi.unstubAllGlobals())

describe('useFreshReplies', () => {
  it('does not reveal the history, only a reply that arrives later, and keeps it fresh on re-render', () => {
    const { result, rerender } = renderHook(({ c }) => useFreshReplies(c, false, true), { initialProps: { c: conv('c1', [msg('a')]) } })
    expect([...result.current]).toEqual([])
    rerender({ c: conv('c1', [msg('a'), msg('u', 'user'), msg('b')]) })
    expect([...result.current]).toEqual(['b'])
    rerender({ c: conv('c1', [msg('a'), msg('u', 'user'), msg('b')]) })
    expect([...result.current]).toEqual(['b'])
  })

  it('does not reveal a conversation opened later, a long answer, or anything when disabled', () => {
    const { result, rerender } = renderHook(({ c, on }) => useFreshReplies(c, false, on), { initialProps: { c: conv('c1', []), on: true } })
    rerender({ c: conv('c2', [msg('x')]), on: true })
    expect([...result.current]).toEqual([])
    rerender({ c: conv('c2', [msg('x'), msg('long', 'assistant', 'a'.repeat(MAX_REVEAL_CHARS + 1))]), on: true })
    expect([...result.current]).toEqual([])
    rerender({ c: conv('c2', [msg('x'), msg('y')]), on: false })
    expect([...result.current]).toEqual([])
  })

  it('is off under prefers-reduced-motion', () => {
    vi.stubGlobal('matchMedia', () => ({ matches: true }))
    const { result, rerender } = renderHook(({ c }) => useFreshReplies(c, false, true), { initialProps: { c: conv('c1', []) } })
    rerender({ c: conv('c1', [msg('b')]) })
    expect([...result.current]).toEqual([])
  })
})
