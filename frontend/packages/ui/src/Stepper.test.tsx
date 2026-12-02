import { fireEvent, render, screen } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { Stepper } from './Stepper'

const steps = [{ label: 'Empresa' }, { label: 'Ativos' }, { label: 'Revisão' }]

describe('Stepper', () => {
  it('is a named list that marks the current step and says each status in words', () => {
    render(<Stepper steps={steps} current={1} label="Passos do registo" />)
    expect(screen.getByRole('navigation', { name: 'Passos do registo' })).toBeInTheDocument()
    const items = screen.getAllByRole('listitem')
    expect(items[1]).toHaveAttribute('aria-current', 'step')
    expect(items[0]).toHaveTextContent('Empresa (concluído)')
    expect(items[1]).toHaveTextContent('Ativos (passo atual)')
    expect(items[2]).toHaveTextContent('Revisão (por fazer)')
  })

  it('lets you go back to a done step, never forward', () => {
    const onStepClick = vi.fn()
    render(<Stepper steps={steps} current={1} label="Passos" onStepClick={onStepClick} />)
    fireEvent.click(screen.getByRole('button', { name: /Empresa/ }))
    expect(onStepClick).toHaveBeenCalledWith(0)
    expect(screen.getAllByRole('button')).toHaveLength(1)
  })

  it('fills the current step and keeps every step on one line', () => {
    render(<Stepper steps={steps} current={1} label="Passos" />)
    const [, current] = screen.getAllByRole('listitem')
    expect(current.querySelector('[aria-hidden].rounded-full')).toHaveClass('bg-brand', 'text-white')
    expect(screen.getByRole('list')).not.toHaveClass('flex-wrap')
  })

  it('keeps a truncated label reachable and, on narrow screens, shows only the current one', () => {
    render(<Stepper steps={steps} current={1} label="Passos" />)
    const items = screen.getAllByRole('listitem')
    items.forEach((item, i) => expect(item).toHaveAttribute('title', steps[i].label))
    const labels = steps.map((step) => screen.getByText(step.label, { exact: false, selector: '.truncate' }))
    expect(labels[1]).not.toHaveClass('max-sm:sr-only')
    expect(labels[0]).toHaveClass('max-sm:sr-only')
    expect(labels[2]).toHaveClass('max-sm:sr-only')
  })

  it('ticks done steps and numbers the others', () => {
    render(<Stepper steps={steps} current={1} label="Passos" />)
    const [done, current, todo] = screen.getAllByRole('listitem').map((item) => item.querySelector('.rounded-full[aria-hidden]'))
    expect(done?.querySelector('svg')).toBeInTheDocument()
    expect(current).toHaveTextContent('2')
    expect(todo).toHaveTextContent('3')
  })
})
