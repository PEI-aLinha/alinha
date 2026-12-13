import { cleanup, fireEvent, render, screen, within } from '@testing-library/react'
import { afterEach, describe, expect, it } from 'vitest'
import { MonthCalendar, type CalendarEntry } from './MonthCalendar'

afterEach(cleanup)

const TODAY = '2026-12-14'
const entry = (id: string, date: string, over: Partial<CalendarEntry> = {}): CalendarEntry => ({ id, date, title: `Tarefa ${id}`, tone: 'later', ...over })

describe('MonthCalendar', () => {
  it('shows the month of today as a grid of whole weeks, Monday first', () => {
    render(<MonthCalendar entries={[]} today={TODAY} />)

    expect(screen.getByRole('heading', { name: /dezembro de 2026/i })).toBeTruthy()
    expect(screen.getAllByRole('columnheader').map((h) => h.textContent)).toEqual(['seg', 'ter', 'qua', 'qui', 'sex', 'sáb', 'dom'])
    // December 2026 starts on a Tuesday and has 31 days: 5 rows of 7.
    expect(screen.getAllByRole('gridcell')).toHaveLength(35)
  })

  it('puts what has a date on its day and says late work in words', () => {
    render(<MonthCalendar today={TODAY} entries={[entry('a', '2026-12-10', { tone: 'overdue' }), entry('b', '2026-12-10'), entry('c', '2026-12-20')]} />)

    expect(screen.getByRole('button', { name: /quinta-feira, 10 de dezembro: 2 itens, 1 em atraso/i })).toBeTruthy()
    expect(screen.getByRole('button', { name: /domingo, 20 de dezembro: 1 item$/i })).toBeTruthy()
    expect(screen.getByRole('button', { name: /segunda-feira, 14 de dezembro, hoje: nada com data/i })).toBeTruthy()
  })

  it('opens the list of a day, with its detail and action, and closes it again', () => {
    render(<MonthCalendar today={TODAY} entries={[entry('a', '2026-12-10', { title: 'Rever o acesso remoto', detail: 'Tarefa · NIS2', tone: 'overdue', action: <a href="#x">Responder</a> })]} />)

    fireEvent.click(screen.getByRole('button', { name: /10 de dezembro/i }))

    const day = screen.getByRole('region', { name: /Dia quinta-feira, 10 de dezembro/i })
    expect(within(day).getByText('Rever o acesso remoto')).toBeTruthy()
    expect(within(day).getByText('Tarefa · NIS2')).toBeTruthy()
    expect(within(day).getByText('Em atraso')).toBeTruthy()
    expect(within(day).getByRole('link', { name: 'Responder' })).toBeTruthy()

    fireEvent.click(screen.getByRole('button', { name: /10 de dezembro/i }))
    expect(screen.queryByRole('region', { name: /Dia quinta-feira/i })).toBeNull()
  })

  it('says so when a chosen day has nothing', () => {
    render(<MonthCalendar today={TODAY} entries={[]} />)

    fireEvent.click(screen.getByRole('button', { name: /^quinta-feira, 3 de dezembro/i }))

    expect(screen.getByText('Nada com data neste dia.')).toBeTruthy()
  })

  it('moves between months, shows the entries of the month it is on and comes back to today', () => {
    render(<MonthCalendar today={TODAY} entries={[entry('jan', '2027-01-15', { title: 'Renovar a avaliação' })]} />)
    expect(screen.queryByRole('button', { name: /15 de janeiro/i })).toBeNull()

    fireEvent.click(screen.getByRole('button', { name: 'Mês seguinte' }))

    expect(screen.getByRole('heading', { name: /janeiro de 2027/i })).toBeTruthy()
    expect(screen.getByText('Renovar a avaliação')).toBeTruthy()
    fireEvent.click(screen.getByRole('button', { name: 'Hoje' }))
    expect(screen.getByRole('heading', { name: /dezembro de 2026/i })).toBeTruthy()
    expect(screen.queryByRole('button', { name: 'Hoje' })).toBeNull()
    fireEvent.click(screen.getByRole('button', { name: 'Mês anterior' }))
    expect(screen.getByRole('heading', { name: /novembro de 2026/i })).toBeTruthy()
  })

  it('shows two entries on a day and counts the rest', () => {
    render(<MonthCalendar today={TODAY} entries={['a', 'b', 'c', 'd'].map((id) => entry(id, '2026-12-16'))} />)

    expect(screen.getByText('+2')).toBeTruthy()
  })

  it('crosses a year at the edges', () => {
    render(<MonthCalendar today="2026-12-14" entries={[]} />)
    fireEvent.click(screen.getByRole('button', { name: 'Mês seguinte' }))
    fireEvent.click(screen.getByRole('button', { name: 'Mês seguinte' }))

    expect(screen.getByRole('heading', { name: /fevereiro de 2027/i })).toBeTruthy()
    // February 2027 starts on a Monday and has 28 days: exactly 4 rows.
    expect(screen.getAllByRole('gridcell')).toHaveLength(28)
  })
})
