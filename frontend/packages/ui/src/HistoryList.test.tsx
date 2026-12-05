import { render, screen, within } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import { HistoryList, type HistoryItem } from './HistoryList'

const item = (over: Partial<HistoryItem>): HistoryItem => ({
  id: 'e1',
  actor: { name: 'Marta Costa', kind: 'person' },
  summary: 'alterou o nível do risco',
  at: '2026-12-05T14:03:00Z',
  when: '5 dez 2026, 14:03',
  ...over,
})

describe('HistoryList', () => {
  it('lists who did what and when, in the order given', () => {
    render(<HistoryList items={[item({}), item({ id: 'e2', actor: { name: 'Sistema', kind: 'system' }, summary: 'recolheu evidências', context: 'GitHub' })]} />)

    const [first, second] = within(screen.getByRole('list', { name: 'Histórico de alterações' })).getAllByRole('listitem')
    expect(first).toHaveTextContent('Marta Costa alterou o nível do risco')
    expect(within(first).getByText('5 dez 2026, 14:03')).toHaveAttribute('datetime', '2026-12-05T14:03:00Z')
    expect(within(first).getByText('MC')).toBeInTheDocument()
    expect(second).toHaveTextContent('Sistema recolheu evidências')
    expect(second).toHaveTextContent('GitHub')
    expect(within(second).queryByText('S')).not.toBeInTheDocument()
  })

  it('labels a change carrying AI content', () => {
    render(<HistoryList items={[item({ aiGenerated: true }), item({ id: 'e2' })]} />)

    const [ai, human] = screen.getAllByRole('listitem')
    expect(within(ai).getByText('Gerado por IA')).toBeInTheDocument()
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
