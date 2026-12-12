import { useRef } from 'react'
import type { Conversation } from './api'

/** Longer answers just appear: the sweep is meant for a few lines. */
export const MAX_REVEAL_CHARS = 1200

const prefersReducedMotion = () => typeof window !== 'undefined' && window.matchMedia?.('(prefers-reduced-motion: reduce)').matches === true

/**
 * The ids of assistant replies that arrived in this session (not the history the conversation opened with, and not on
 * a re-render: once fresh, always fresh, so the CSS animation is not restarted). A new conversation that gets its id
 * while a question is in flight keeps its reply fresh.
 */
export function useFreshReplies(conversation: Conversation | undefined, busy: boolean, enabled: boolean): ReadonlySet<string> {
  const state = useRef<{ id: string | undefined; seen: Set<string>; fresh: Set<string>; wasBusy: boolean; started: boolean }>(
    { id: undefined, seen: new Set(), fresh: new Set(), wasBusy: false, started: false },
  )
  const s = state.current
  const messages = conversation?.messages ?? []
  const keepFresh = s.started && s.id === undefined && s.wasBusy
  if (!s.started || (conversation?.id !== s.id && !keepFresh)) {
    s.seen = new Set(messages.map((m) => m.id))
    s.fresh = new Set()
  }
  s.started = true
  s.id = conversation?.id
  s.wasBusy = busy
  if (!enabled || prefersReducedMotion()) return new Set()
  for (const m of messages) {
    if (s.seen.has(m.id)) continue
    s.seen.add(m.id)
    if (m.role === 'assistant' && m.text.length <= MAX_REVEAL_CHARS) s.fresh.add(m.id)
  }
  return s.fresh
}
