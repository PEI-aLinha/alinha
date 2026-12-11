import { describe, expect, it } from 'vitest'
import type { Conversation } from './api'
import { groupByDate } from './history'

const NOW = new Date('2026-12-11T12:00:00')
const at = (id: string, updatedAt: string) => ({ id, updatedAt }) as Conversation
const labels = (...conversations: Conversation[]) =>
  groupByDate(conversations, NOW).map((g) => [g.label, g.conversations.map((c) => c.id)])

describe('groupByDate', () => {
  it('groups by day: today, the last seven days, and the rest, keeping the order', () => {
    expect(labels(
      at('a', '2026-12-11T09:00:00'), at('b', '2026-12-11T00:00:00'), at('c', '2026-12-10T23:59:00'),
      at('d', '2026-12-05T00:00:00'), at('e', '2026-12-04T23:59:00'),
    )).toEqual([['Hoje', ['a', 'b']], ['Esta semana', ['c', 'd']], ['Anteriores', ['e']]])
  })

  it('leaves out the groups with nothing, and puts an unreadable date last', () => {
    expect(labels(at('a', 'nonsense'))).toEqual([['Anteriores', ['a']]])
    expect(labels()).toEqual([])
  })
})
