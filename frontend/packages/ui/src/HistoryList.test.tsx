import { render, screen, within } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import { HistoryList, type HistoryItem } from './HistoryList'

const item = (over: Partial<HistoryItem>): HistoryItem => ({
  id: 'e1',
  actor: { name: 'Marta Costa', kind: 'person' },
  summary: 'Alterou um risco',
  at: '2026-12-05T14:03:00Z',
  when: '5 dez 2026, 14:03',
  ...over,
})

describe('HistoryList', () => {
  it('lists who did what and when, in the order given', () => {
    render(<HistoryList items={[item({ details: 'Nível: Médio → Alto' }), item({ id: 'e2', actor: { name: 'Sistema', kind: 'system' }, summary: 'A avaliação foi analisada', context: 'Avaliação' })]} />)

    const [first, second] = within(screen.getByRole('list', { name: 'Histórico de alterações' })).getAllByRole('listitem')
    expect(within(first).getByText('Alterou um risco')).toBeInTheDocument()
    expect(within(first).getByText('Nível: Médio → Alto')).toBeInTheDocument()
    expect(within(first).getByText('Marta Costa')).toBeInTheDocument()
    expect(within(first).getByText('5 dez 2026, 14:03')).toHaveAttribute('datetime', '2026-12-05T14:03:00Z')
    expect(within(first).getByText('MC')).toBeInTheDocument()
    expect(within(second).getByText('A avaliação foi analisada')).toBeInTheDocument()
    expect(within(second).getByText('Sistema')).toBeInTheDocument()
    expect(second).toHaveTextContent('Avaliação')
    expect(within(second).queryByText('S')).not.toBeInTheDocument()
  })

  it('labels a change carrying AI content', () => {
    render(<HistoryList items={[item({ aiGenerated: true }), item({ id: 'e2' })]} />)

    const [ai, human] = screen.getAllByRole('listitem')
    expect(within(ai).getByText('Gerado por IA')).toHaveClass('border-brand-soft', 'text-brand')
    expect(within(human).queryByText('Gerado por IA')).not.toBeInTheDocument()
  })

  it('says when there is nothing yet, with the page\'s own wording if given', () => {
    const { rerender } = render(<HistoryList items={[]} />)
    expect(screen.getByText('Ainda não há alterações registadas.')).toBeInTheDocument()

    rerender(<HistoryList items={[]} empty="Nenhuma alteração neste período." />)
    expect(screen.getByText('Nenhuma alteração neste período.')).toBeInTheDocument()
    expect(screen.queryByRole('list')).not.toBeInTheDocument()
  })
})
