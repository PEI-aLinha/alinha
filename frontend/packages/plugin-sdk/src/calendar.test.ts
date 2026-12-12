import { describe, expect, it } from 'vitest'
import { buildCalendar, monthLabel, RENEWAL_MONTHS, renewalDate, type CalendarInput } from './calendar'

const TODAY = '2026-12-14'
const base: CalendarInput = { actions: [], tasks: [], frameworks: [] }
const action = (id: string, dueOn: string | null, over: object = {}) => ({ id, title: `Ação ${id}`, dueOn, rank: 1, status: 'open', assigneeId: null, frameworkTitle: 'NIS2', framework: 'nis2-qnrcs', ...over })
const task = (id: string, dueDate: string | null, over: object = {}) => ({ id, title: `Tarefa ${id}`, dueDate, status: 'open', typeLabel: 'Pergunta', ...over })

describe('renewalDate', () => {
  it('is twelve months after the validation, on the same day', () => {
    expect(RENEWAL_MONTHS).toBe(12)
    expect(renewalDate('2026-03-10T09:00:00Z')).toBe('2027-03-10')
  })
  it('keeps the last day of a shorter month (29 February does not exist the next year)', () => {
    expect(renewalDate('2028-02-29T09:00:00Z')).toBe('2029-02-28')
  })
})

describe('buildCalendar', () => {
  it('lists actions, tasks and renewals together, by date', () => {
    const items = buildCalendar({
      actions: [action('a', '2026-12-20')],
      tasks: [task('t', '2026-12-16')],
      frameworks: [{ framework: 'nis2-qnrcs', title: 'NIS2', validatedAt: '2026-01-05T10:00:00Z' }],
    }, TODAY)
    expect(items.map((i) => [i.kind, i.date])).toEqual([['task', '2026-12-16'], ['action', '2026-12-20'], ['renewal', '2027-01-05']])
  })

  it('shows the renewal once when its task exists (same title and date)', () => {
    const items = buildCalendar({
      actions: [],
      tasks: [{ ...task('r', '2027-01-05'), title: 'Refazer a avaliação NIS2' }],
      frameworks: [{ framework: 'nis2-qnrcs', title: 'NIS2', validatedAt: '2026-01-05T10:00:00Z' }],
    }, TODAY)
    expect(items.map((i) => [i.kind, i.date])).toEqual([['task', '2027-01-05']])
  })

  it('leaves out what is done and what has no date', () => {
    const items = buildCalendar({
      actions: [action('a', null), action('b', '2026-12-20', { status: 'done' })],
      tasks: [task('t', null), task('u', '2026-12-20', { status: 'done' })],
      frameworks: [],
    }, TODAY)
    expect(items).toEqual([])
  })

  it('marks what is late and what is due within a week', () => {
    const items = buildCalendar({ ...base, actions: [action('a', '2026-12-01'), action('b', '2026-12-21'), action('c', '2026-12-22')] }, TODAY)
    expect(items.map((i) => [i.id, i.urgency])).toEqual([['action:a', 'overdue'], ['action:b', 'soon'], ['action:c', 'later']])
  })

  it('shows a renewal that is already overdue, and one that is due within thirty days as soon', () => {
    const late = buildCalendar({ ...base, frameworks: [{ framework: 'x', title: 'X', validatedAt: '2025-11-01T00:00:00Z' }] }, TODAY)
    const near = buildCalendar({ ...base, frameworks: [{ framework: 'x', title: 'X', validatedAt: '2026-01-05T00:00:00Z' }] }, TODAY)
    const far = buildCalendar({ ...base, frameworks: [{ framework: 'x', title: 'X', validatedAt: '2026-10-05T00:00:00Z' }] }, TODAY)
    expect(late[0].urgency).toBe('overdue')
    expect(near[0].urgency).toBe('soon')
    expect(far[0].urgency).toBe('later')
  })

  it('puts items of the same day in a stable order: overdue first, then kind, then title', () => {
    const items = buildCalendar({ ...base, actions: [action('b', '2026-12-20'), action('a', '2026-12-20')], tasks: [task('z', '2026-12-20')] }, TODAY)
    expect(items.map((i) => i.id)).toEqual(['task:z', 'action:a', 'action:b'])
  })
})

describe('monthLabel', () => {
  it('names the month in Portuguese', () => {
    expect(monthLabel('2026-12-20')).toBe('dezembro de 2026')
  })

  it('lists an action once when a task was made from it (same title, same day)', () => {
    const items = buildCalendar({
      actions: [
        { id: 'a1', title: 'Política de Cibersegurança', dueOn: '2026-12-20', frameworkTitle: 'NIS2' },
        { id: 'a2', title: 'Cópias de segurança', dueOn: '2026-12-20', frameworkTitle: 'NIS2' },
      ],
      tasks: [{ id: 't1', title: 'Política de Cibersegurança', dueDate: '2026-12-20', status: 'open', typeLabel: 'Ação do plano' }],
      frameworks: [],
    }, '2026-12-12')

    expect(items.map((i) => `${i.kind}:${i.title}`)).toEqual(['task:Política de Cibersegurança', 'action:Cópias de segurança'])
  })

  it('keeps an action and a task with the same title but another day', () => {
    const items = buildCalendar({
      actions: [{ id: 'a1', title: 'Inventário', dueOn: '2026-12-20', frameworkTitle: 'NIS2' }],
      tasks: [{ id: 't1', title: 'Inventário', dueDate: '2026-12-22', status: 'open', typeLabel: 'Ação do plano' }],
      frameworks: [],
    }, '2026-12-12')

    expect(items).toHaveLength(2)
  })

  it('keeps where an item is: the roadmap for an action, the task\'s own link for a task, nothing for a renewal', () => {
    const input: CalendarInput = {
      actions: [{ id: 'a1', title: 'Ação', dueOn: '2026-12-20', status: 'todo', frameworkTitle: 'NIS2' }],
      tasks: [{ id: 't1', title: 'Responder', dueDate: '2026-12-21', status: 'open', typeLabel: 'Pergunta', link: 'assessment/q-1' }, { id: 't2', title: 'Sem link', dueDate: '2026-12-22', status: 'open', typeLabel: 'Tarefa', link: null }],
      frameworks: [{ framework: 'nis2', title: 'NIS2', validatedAt: '2026-01-10T00:00:00Z' }],
    }

    const byId = Object.fromEntries(buildCalendar(input, TODAY).map((i) => [i.id, i.href]))

    expect(byId).toEqual({ 'action:a1': 'roadmap', 'task:t1': 'assessment/q-1', 'task:t2': undefined, 'renewal:nis2': undefined })
  })
})
