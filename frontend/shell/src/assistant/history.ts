import type { Conversation } from './api'

const DAYS_IN_WEEK = 7

export interface HistoryGroup {
  label: string
  conversations: readonly Conversation[]
}

/** The conversations of «Histórico» by when they last changed, each group in the order given (newest first). */
export function groupByDate(conversations: readonly Conversation[], now: Date = new Date()): HistoryGroup[] {
  const startOfDay = (daysAgo: number) => new Date(now.getFullYear(), now.getMonth(), now.getDate() - daysAgo).getTime()
  const today = startOfDay(0)
  const week = startOfDay(DAYS_IN_WEEK - 1)
  const labelFor = (c: Conversation) => {
    const at = Date.parse(c.updatedAt)
    if (at >= today) return 'Hoje'
    return at >= week ? 'Esta semana' : 'Anteriores'
  }
  return ['Hoje', 'Esta semana', 'Anteriores']
    .map((label) => ({ label, conversations: conversations.filter((c) => labelFor(c) === label) }))
    .filter((group) => group.conversations.length > 0)
}
