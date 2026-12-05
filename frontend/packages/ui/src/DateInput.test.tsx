import { useState } from 'react'
import { fireEvent, render, screen } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { DateInput, formatPtDate, parsePtDate } from './DateInput'
import { Field } from './Field'

interface ControlledProps {
  initial?: string
  onChange?: (v: string) => void
  /** Whether the parent stores what it is given (a form may refuse `''` and keep its old date). */
  accept?: (v: string) => boolean
  min?: string
  max?: string
}

function Controlled({ initial = '', onChange = () => {}, accept = () => true, min, max }: ControlledProps) {
  const [value, setValue] = useState(initial)
  return (
    <>
      <Field label="Desde" optional>
        {(p) => <DateInput id={p.id} describedBy={p.describedBy} value={value} min={min} max={max}
          onChange={(v) => { if (accept(v)) setValue(v); onChange(v) }} />}
      </Field>
      <button type="button" onClick={() => setValue('')}>Limpar</button>
      <output>{value}</output>
    </>
  )
}

const field = () => screen.getByRole('textbox', { name: /Desde/ })

describe('parsePtDate / formatPtDate', () => {
  it('reads dd/mm/aaaa and an ISO date, only for real days', () => {
    expect(parsePtDate('05/12/2026')).toBe('2026-12-05')
    expect(parsePtDate(' 2026-12-05 ')).toBe('2026-12-05')
    expect(parsePtDate('29/02/2028')).toBe('2028-02-29')
    expect(parsePtDate('29/02/2027')).toBeNull()
    expect(parsePtDate('31/04/2026')).toBeNull()
    expect(parsePtDate('12/2026')).toBeNull()
    expect(parsePtDate('')).toBeNull()
  })

  it('writes an ISO date as dd/mm/aaaa, and nothing for anything else', () => {
    expect(formatPtDate('2026-12-05')).toBe('05/12/2026')
    expect(formatPtDate('')).toBe('')
    expect(formatPtDate('5 Dec')).toBe('')
  })
})

describe('DateInput', () => {
  it('shows the value as dd/mm/aaaa, labelled by its Field', () => {
    render(<Controlled initial="2026-11-03" />)

    expect(field()).toHaveValue('03/11/2026')
    expect(field()).toHaveAttribute('placeholder', 'dd/mm/aaaa')
  })

  it('puts the slashes in while typing and hands out the ISO date once it is a real day', () => {
    const onChange = vi.fn()
    render(<Controlled onChange={onChange} />)

    fireEvent.change(field(), { target: { value: '0512' } })
    expect(field()).toHaveValue('05/12')
    expect(onChange).not.toHaveBeenCalled()

    fireEvent.change(field(), { target: { value: '05122026' } })
    expect(field()).toHaveValue('05/12/2026')
    expect(onChange).toHaveBeenLastCalledWith('2026-12-05')
  })

  it('takes a pasted ISO date', () => {
    render(<Controlled />)

    fireEvent.change(field(), { target: { value: '2026-01-31' } })

    expect(field()).toHaveValue('31/01/2026')
    expect(screen.getByRole('status')).toHaveTextContent('2026-01-31')
  })

  it('clears the value when the date becomes incomplete, and marks a day that does not exist once left', () => {
    const onChange = vi.fn()
    render(<Controlled initial="2026-12-05" onChange={onChange} />)

    fireEvent.change(field(), { target: { value: '31/04/2026' } })
    expect(onChange).toHaveBeenLastCalledWith('')
    expect(field()).not.toHaveAttribute('aria-invalid')

    fireEvent.blur(field())
    expect(field()).toHaveAttribute('aria-invalid', 'true')
  })

  it('follows a value set from outside, such as a reset', () => {
    render(<Controlled initial="2026-12-05" />)

    fireEvent.click(screen.getByRole('button', { name: 'Limpar' }))

    expect(field()).toHaveValue('')
  })

  it('takes a day chosen in the calendar', () => {
    const { container } = render(<Controlled />)
    const calendar = container.querySelector('input[type="date"]')!

    fireEvent.change(calendar, { target: { value: '2026-10-01' } })

    expect(field()).toHaveValue('01/10/2026')
    expect(screen.getByRole('status')).toHaveTextContent('2026-10-01')
  })

  it('opens the calendar from its button, and keeps the hidden calendar out of the tab order', () => {
    const { container } = render(<Controlled />)
    const calendar = container.querySelector<HTMLInputElement>('input[type="date"]')!
    const showPicker = vi.fn()
    calendar.showPicker = showPicker

    fireEvent.click(screen.getByRole('button', { name: 'Abrir calendário' }))

    expect(showPicker).toHaveBeenCalledOnce()
    expect(calendar).toHaveAttribute('tabindex', '-1')
    expect(calendar).toHaveAttribute('aria-hidden', 'true')
  })

  it('still takes typing when the browser refuses to open the calendar', () => {
    const { container } = render(<Controlled />)
    container.querySelector<HTMLInputElement>('input[type="date"]')!.showPicker = () => { throw new DOMException('NotAllowedError') }

    fireEvent.click(screen.getByRole('button', { name: 'Abrir calendário' }))
    fireEvent.change(field(), { target: { value: '01012026' } })

    expect(field()).toHaveValue('01/01/2026')
  })

  it('refuses a typed date before min, like a day that does not exist', () => {
    const onChange = vi.fn()
    render(<Controlled initial="2026-06-01" min="2026-01-01" onChange={onChange} />)

    fireEvent.change(field(), { target: { value: '31122025' } })
    expect(onChange).toHaveBeenLastCalledWith('')

    fireEvent.blur(field())
    expect(field()).toHaveAttribute('aria-invalid', 'true')
    expect(field()).toHaveValue('31/12/2025')
  })

  it('refuses a pasted date after max, and takes max itself', () => {
    const onChange = vi.fn()
    render(<Controlled max="2026-12-31" onChange={onChange} />)

    fireEvent.change(field(), { target: { value: '2030-01-01' } })
    fireEvent.blur(field())
    expect(onChange).not.toHaveBeenCalled()
    expect(field()).toHaveAttribute('aria-invalid', 'true')

    fireEvent.change(field(), { target: { value: '31/12/2026' } })
    expect(onChange).toHaveBeenLastCalledWith('2026-12-31')
    expect(field()).not.toHaveAttribute('aria-invalid')
  })

  it('shows the date the form kept, once left, when the parent refuses the change', () => {
    render(<Controlled initial="2026-12-05" accept={(v) => v !== ''} />)

    fireEvent.change(field(), { target: { value: '05/12' } })
    expect(field()).toHaveValue('05/12')

    fireEvent.blur(field())
    expect(field()).toHaveValue('05/12/2026')
    expect(field()).not.toHaveAttribute('aria-invalid')
    expect(screen.getByRole('status')).toHaveTextContent('2026-12-05')
  })
})
