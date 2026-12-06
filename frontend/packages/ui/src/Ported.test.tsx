import { fireEvent, render, screen } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { DiscardDialog, HighlightCard, NotFoundState, ProgressBar } from './index'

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
