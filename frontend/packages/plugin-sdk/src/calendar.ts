export const RENEWAL_MONTHS = 12
/** A renewal is "soon" this many days ahead, an action or task this many. */
const RENEWAL_SOON_DAYS = 30
const SOON_DAYS = 7

export type CalendarKind = 'task' | 'action' | 'renewal'
export type CalendarUrgency = 'overdue' | 'soon' | 'later'

export interface CalendarItem {
  id: string
  kind: CalendarKind
  title: string
  /** Where it comes from: the framework of an action, the kind of work of a task. */
  context: string
  date: string
  urgency: CalendarUrgency
  /** Where the work is, relative to the area (`roadmap`, `assessment/<id>`): the page turns it into a link. */
  href?: string
}

interface DatedAction { id: string; title: string; dueOn: string | null; status?: string; frameworkTitle: string }
interface DatedTask { id: string; title: string; dueDate: string | null; status: string; typeLabel: string; link?: string | null }
interface ValidatedFramework { framework: string; title: string; validatedAt: string }

export interface CalendarInput {
  actions: readonly DatedAction[]
  tasks: readonly DatedTask[]
  frameworks: readonly ValidatedFramework[]
}

/** The roadmap page, where an action with a deadline is followed. */
const ACTION_HREF = 'roadmap'
const KIND_ORDER: Record<CalendarKind, number> = { task: 0, action: 1, renewal: 2 }

/** The day an assessment validated at [validatedAt] should be redone: [RENEWAL_MONTHS] later, on the last day of a shorter month. */
export function renewalDate(validatedAt: string): string {
  const [year, month, day] = validatedAt.slice(0, 10).split('-').map(Number) as [number, number, number]
  const target = new Date(Date.UTC(year, month - 1 + RENEWAL_MONTHS, 1))
  const lastDay = new Date(Date.UTC(target.getUTCFullYear(), target.getUTCMonth() + 1, 0)).getUTCDate()
  target.setUTCDate(Math.min(day, lastDay))
  return target.toISOString().slice(0, 10)
}

function plusDays(date: string, days: number): string {
  const d = new Date(`${date}T00:00:00Z`)
  d.setUTCDate(d.getUTCDate() + days)
  return d.toISOString().slice(0, 10)
}

function urgency(date: string, today: string, soonDays: number): CalendarUrgency {
  if (date < today) return 'overdue'
  return date <= plusDays(today, soonDays) ? 'soon' : 'later'
}

/**
 * What has a date, in one list, soonest first: the roadmap's actions, the team's tasks and the day each validated
 * assessment should be redone (12 months after its validation). Done work and work without a date are left out.
 * Read-only: the calendar shows dates the platform already holds and sets none.
 */
export function buildCalendar(input: CalendarInput, today: string): CalendarItem[] {
  const actions = input.actions
    .filter((a): a is DatedAction & { dueOn: string } => a.dueOn !== null && a.status !== 'done')
    .map((a): CalendarItem => ({ id: `action:${a.id}`, kind: 'action', title: a.title, context: a.frameworkTitle, date: a.dueOn, urgency: urgency(a.dueOn, today, SOON_DAYS), href: ACTION_HREF }))
  const tasks = input.tasks
    .filter((t): t is DatedTask & { dueDate: string } => t.dueDate !== null && t.status === 'open')
    .map((t): CalendarItem => ({ id: `task:${t.id}`, kind: 'task', title: t.title, context: t.typeLabel, date: t.dueDate, urgency: urgency(t.dueDate, today, SOON_DAYS), ...(t.link ? { href: t.link } : {}) }))
  // A task made from an action is the same piece of work: show the task, which has someone to do it.
  const taskKeys = new Set(tasks.map((t) => `${t.title}|${t.date}`))
  // Validating also creates the renewal as a task (assessment's `assessment-renewal`, same title and date): show the task.
  const renewals = input.frameworks.map((f): CalendarItem => {
    const date = renewalDate(f.validatedAt)
    return { id: `renewal:${f.framework}`, kind: 'renewal', title: `Refazer a avaliação ${f.title}`, context: 'Renovação anual', date, urgency: urgency(date, today, RENEWAL_SOON_DAYS) }
  }).filter((r) => !taskKeys.has(`${r.title}|${r.date}`))
  return [...actions.filter((a) => !taskKeys.has(`${a.title}|${a.date}`)), ...tasks, ...renewals].sort(
    (a, b) => a.date.localeCompare(b.date) || KIND_ORDER[a.kind] - KIND_ORDER[b.kind] || a.title.localeCompare(b.title, 'pt'),
  )
}

/** "dezembro de 2026" for a `yyyy-MM-dd` date. */
export function monthLabel(date: string): string {
  return new Intl.DateTimeFormat('pt-PT', { month: 'long', year: 'numeric', timeZone: 'UTC' }).format(new Date(`${date}T00:00:00Z`))
}
