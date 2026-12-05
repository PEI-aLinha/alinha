import { fireEvent, render, screen } from '@testing-library/react'
import { useState } from 'react'
import { describe, expect, it, vi } from 'vitest'
import { DateInput, DiscardDialog, HighlightCard, HistoryList, NotFoundState, ProgressBar, displayToIso, isoToDisplay } from './index'

describe('ProgressBar', () => {
  it('names itself and exposes its value to assistive technology', () => {
    render(<ProgressBar value={3} max={12} label="Perguntas respondidas" />)
    const bar = screen.getByRole('progressbar', { name: 'Perguntas respondidas' })
    expect(bar).toHaveAttribute('aria-valuenow', '3')
    expect(bar).toHaveAttribute('aria-valuemax', '12')
  })

  it('never fills past the track and copes with an empty total', () => {
    const { container, rerender } = render(<ProgressBar value={20} max={10} label="x" />)
    expect((container.querySelector('[role=progressbar] > div') as HTMLElement).style.transform).toBe('scaleX(1)')
    rerender(<ProgressBar value={0} max={0} label="x" />)
    expect((container.querySelector('[role=progressbar] > div') as HTMLElement).style.transform).toBe('scaleX(0)')
  })
})

describe('DiscardDialog', () => {
  it('names what is discarded for a new record and asks before losing it', () => {
    const onKeep = vi.fn()
    const onDiscard = vi.fn()
    render(<DiscardDialog open what="este risco" onKeep={onKeep} onDiscard={onDiscard} />)
    expect(screen.getByRole('dialog', { name: 'Descartar este risco?' })).toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: 'Continuar a editar' }))
    expect(onKeep).toHaveBeenCalled()
    fireEvent.click(screen.getByRole('button', { name: 'Descartar' }))
    expect(onDiscard).toHaveBeenCalled()
  })

  it('talks about the changes, not the record, when it already exists', () => {
    render(<DiscardDialog open isNew={false} what="este risco" onKeep={() => {}} onDiscard={() => {}} />)
    expect(screen.getByRole('dialog', { name: 'Descartar as alterações?' })).toBeInTheDocument()
  })
})

describe('HighlightCard and NotFoundState', () => {
  it('shows the title, the line above it and the action', () => {
    render(<HighlightCard eyebrow="Resultado" title="Nível substancial" action={<button type="button">Ver</button>}>Detalhe</HighlightCard>)
    expect(screen.getByRole('heading', { level: 2, name: 'Nível substancial' })).toBeInTheDocument()
    expect(screen.getByText('Resultado')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Ver' })).toBeInTheDocument()
  })

  it('offers a way out of a page that does not exist', () => {
    render(<NotFoundState headingLevel={1} action={<a href="/">Ir para o início</a>} />)
    expect(screen.getByRole('heading', { level: 1, name: 'Não encontrámos esta página' })).toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Ir para o início' })).toBeInTheDocument()
  })
})

describe('HistoryList', () => {
  it('lists who did what, naming the system and the AI without a person', () => {
    render(
      <HistoryList
        items={[
          { id: '1', who: { name: 'Marta Ferreira', initials: 'MF' }, actorType: 'user', summary: 'Alterou a morada', createdAt: '2026-12-05T10:30:00Z' },
          { id: '2', who: null, actorType: 'system', summary: 'Recalculou o nível', createdAt: '2026-12-05T11:00:00Z', context: 'NIS2' },
          { id: '3', who: null, actorType: 'ai', summary: 'Propôs ações', createdAt: '2026-12-05T11:30:00Z' },
        ]}
      />,
    )
    expect(screen.getByText('Marta Ferreira')).toBeInTheDocument()
    expect(screen.getByText('alterou a morada')).toBeInTheDocument()
    expect(screen.getByText('Sistema')).toBeInTheDocument()
    expect(screen.getByText('IA do aLinha')).toBeInTheDocument()
    expect(screen.getAllByRole('listitem')).toHaveLength(3)
  })

  it('says so when there is nothing recorded', () => {
    render(<HistoryList items={[]} />)
    expect(screen.getByText('Ainda não há alterações registadas.')).toBeInTheDocument()
  })
})

describe('DateInput (dd/mm/aaaa)', () => {
  it('converts between the Portuguese text and ISO, refusing days that do not exist', () => {
    expect(isoToDisplay('2026-12-05')).toBe('05/12/2026')
    expect(isoToDisplay('')).toBe('')
    expect(displayToIso('05/12/2026')).toBe('2026-12-05')
    expect(displayToIso('29/02/2028')).toBe('2028-02-29')
    for (const bad of ['31/02/2026', '29/02/2026', '00/01/2026', '12/13/2026', '5/12/2026', '2026-12-05']) expect(displayToIso(bad)).toBeNull()
  })

  function Harness({ initial = '', onValue }: { initial?: string; onValue?: (iso: string) => void }) {
    const [value, setValue] = useState(initial)
    return <DateInput aria-label="Desde" value={value} onValueChange={(iso) => { setValue(iso); onValue?.(iso) }} />
  }

  it('puts the slashes in while typing and reports the ISO date once it is complete', () => {
    const onValue = vi.fn()
    render(<Harness onValue={onValue} />)
    const input = screen.getByLabelText('Desde') as HTMLInputElement
    fireEvent.change(input, { target: { value: '05122026' } })
    expect(input.value).toBe('05/12/2026')
    expect(onValue).toHaveBeenLastCalledWith('2026-12-05')
  })

  it('does not report a half-typed date and flags one that is not a real day', () => {
    const onValue = vi.fn()
    render(<Harness onValue={onValue} />)
    const input = screen.getByLabelText('Desde') as HTMLInputElement
    fireEvent.change(input, { target: { value: '0512' } })
    expect(onValue).not.toHaveBeenCalled()
    fireEvent.change(input, { target: { value: '31022026' } })
    expect(onValue).not.toHaveBeenCalled()
    expect(input).toHaveAttribute('aria-invalid', 'true')
  })

  it('clears the value, and shows a value that arrives from outside', () => {
    const onValue = vi.fn()
    const { rerender } = render(<DateInput aria-label="Desde" value="2026-12-05" onValueChange={onValue} />)
    const input = screen.getByLabelText('Desde') as HTMLInputElement
    expect(input.value).toBe('05/12/2026')
    fireEvent.change(input, { target: { value: '' } })
    expect(onValue).toHaveBeenLastCalledWith('')
    rerender(<DateInput aria-label="Desde" value="2026-01-31" onValueChange={onValue} />)
    expect(input.value).toBe('31/01/2026')
  })
})
