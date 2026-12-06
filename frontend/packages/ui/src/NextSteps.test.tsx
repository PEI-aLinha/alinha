import { fireEvent, render, screen, within } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import { NextSteps, type NextStep } from './NextSteps'

const step = (id: string, done: boolean, over: Partial<NextStep> = {}): NextStep => ({ id, label: `Passo ${id}`, done, ...over })

describe('NextSteps', () => {
  it('numbers the steps, marks the current one and shows only its action and hint', () => {
    render(
      <NextSteps title="Depois das suas respostas" steps={[
        step('a', true, { hint: 'já feito', meta: '7 ativos' }),
        step('b', false, { hint: 'Fica disponível no fim.', action: <button type="button">Ir</button> }),
        step('c', false, { hint: 'Depois.', action: <button type="button">Também</button> }),
      ]} />,
    )

    const list = within(screen.getByRole('region', { name: 'Depois das suas respostas' }))
    const [a, b, c] = list.getAllByRole('listitem')
    expect(within(a).getByLabelText('Feito')).toBeInTheDocument()
    expect(within(a).queryByText('já feito')).not.toBeInTheDocument()
    expect(within(a).getByText('7 ativos')).toBeInTheDocument()
    expect(b).toHaveAttribute('aria-current', 'step')
    expect(within(b).getByText('2')).toBeInTheDocument()
    expect(within(b).getByRole('button', { name: 'Ir' })).toBeInTheDocument()
    expect(within(c).getByText('Depois.')).toBeInTheDocument()
    expect(within(c).queryByRole('button')).not.toBeInTheDocument()
    expect(list.getByText('1 de 3 feitos')).toBeInTheDocument()
  })

  it('folds two or more finished steps into one line that opens them', () => {
    render(<NextSteps steps={[step('a', true), step('b', true), step('c', false)]} />)

    expect(screen.queryByText('Passo a')).not.toBeInTheDocument()
    const fold = screen.getByRole('button', { name: /2 passos concluídos/ })
    expect(fold).toHaveAttribute('aria-expanded', 'false')

    fireEvent.click(fold)

    expect(screen.getByText('Passo a')).toBeInTheDocument()
    expect(fold).toHaveAttribute('aria-expanded', 'true')
  })

  it('does not fold when every step is done', () => {
    render(<NextSteps steps={[step('a', true), step('b', true)]} description="Tudo tratado." />)

    expect(screen.queryByRole('button')).not.toBeInTheDocument()
    expect(screen.getByText('Passo a')).toBeInTheDocument()
    expect(screen.getByText('Tudo tratado.')).toBeInTheDocument()
    expect(screen.getByRole('region', { name: 'O que fazer a seguir' })).toBeInTheDocument()
  })
})
