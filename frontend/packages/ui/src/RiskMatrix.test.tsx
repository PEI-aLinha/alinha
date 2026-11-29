import { fireEvent, render, screen, within } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { RiskMatrix, levelForScore, type RiskBand, type ScaleStep } from './RiskMatrix'

const three: ScaleStep[] = [
  { value: 1, label: 'Baixa' },
  { value: 2, label: 'Média' },
  { value: 3, label: 'Alta' },
]
const impact3: ScaleStep[] = [
  { value: 1, label: 'Baixo' },
  { value: 2, label: 'Médio' },
  { value: 3, label: 'Alto' },
]
const bands3: RiskBand[] = [
  { level: 'low', minScore: 1, maxScore: 2 },
  { level: 'medium', minScore: 3, maxScore: 4 },
  { level: 'high', minScore: 6, maxScore: 9 },
]

const five = (prefix: string): ScaleStep[] => [1, 2, 3, 4, 5].map((v) => ({ value: v, label: `${prefix}${v}` }))
const bands5: RiskBand[] = [
  { level: 'low', minScore: 1, maxScore: 6 },
  { level: 'medium', minScore: 7, maxScore: 14 },
  { level: 'high', minScore: 15, maxScore: 25 },
]

const cells = () => screen.getAllByRole('button')

describe('levelForScore', () => {
  it('finds the band that holds the score, bounds included', () => {
    expect(levelForScore(1, bands3)).toBe('low')
    expect(levelForScore(2, bands3)).toBe('low')
    expect(levelForScore(3, bands3)).toBe('medium')
    expect(levelForScore(9, bands3)).toBe('high')
  })

  it('returns null for a score outside every band', () => {
    expect(levelForScore(5, bands3)).toBeNull()
    expect(levelForScore(0, [])).toBeNull()
  })
})

describe('RiskMatrix', () => {
  it('draws one cell per likelihood and impact pair, highest likelihood first', () => {
    render(<RiskMatrix likelihood={three} impact={impact3} bands={bands3} count={() => 0} />)
    expect(cells()).toHaveLength(9)
    const rows = screen.getAllByRole('rowheader').map((h) => h.textContent)
    expect(rows).toEqual(['Alta', 'Média', 'Baixa'])
    // First cell: highest likelihood, lowest impact.
    expect(cells()[0]).toHaveAccessibleName('Probabilidade Alta, impacto Baixo: nível Médio, 0 riscos')
  })

  it('renders a 5×5 configuration without code changes', () => {
    render(<RiskMatrix likelihood={five('P')} impact={five('I')} bands={bands5} count={(l, i) => (l === 5 && i === 5 ? 2 : 0)} />)
    expect(cells()).toHaveLength(25)
    expect(screen.getByRole('button', { name: 'Probabilidade P5, impacto I5: nível Alto, 2 riscos' })).toHaveAttribute('data-level', 'high')
  })

  it('colours each cell with the level of its band, and a neutral cell when no band holds the score', () => {
    render(<RiskMatrix likelihood={three} impact={impact3} bands={bands3.filter((b) => b.level !== 'medium')} count={() => 1} />)
    const cell = (l: string, i: string) => screen.getByRole('button', { name: new RegExp(`^Probabilidade ${l}, impacto ${i}:`) })
    expect(cell('Alta', 'Alto')).toHaveClass('bg-risk-high')
    expect(cell('Baixa', 'Baixo')).toHaveClass('bg-risk-low')
    expect(cell('Média', 'Médio')).toHaveAttribute('data-level', 'none')
    expect(cell('Média', 'Médio')).toHaveAccessibleName('Probabilidade Média, impacto Médio: nível sem nível, 1 risco')
  })

  it('shows the count and, unless compact, the level word', () => {
    const { rerender } = render(<RiskMatrix likelihood={three} impact={impact3} bands={bands3} count={() => 3} />)
    expect(within(cells()[0]).getByText('Médio')).toBeInTheDocument()
    rerender(<RiskMatrix likelihood={three} impact={impact3} bands={bands3} count={() => 3} compact />)
    expect(within(cells()[0]).queryByText('Médio')).not.toBeInTheDocument()
    expect(within(cells()[0]).getByText('3')).toBeInTheDocument()
  })

  it('selects a cell and clears it when it is pressed again', () => {
    const onSelect = vi.fn()
    const { rerender } = render(<RiskMatrix likelihood={three} impact={impact3} bands={bands3} count={() => 0} onSelect={onSelect} />)
    fireEvent.click(cells()[0])
    expect(onSelect).toHaveBeenLastCalledWith({ likelihood: 3, impact: 1 })

    rerender(<RiskMatrix likelihood={three} impact={impact3} bands={bands3} count={() => 0} onSelect={onSelect} selected={{ likelihood: 3, impact: 1 }} />)
    expect(cells()[0]).toHaveAttribute('aria-pressed', 'true')
    fireEvent.click(cells()[0])
    expect(onSelect).toHaveBeenLastCalledWith(null)
  })

  it('is not clickable without onSelect', () => {
    render(<RiskMatrix likelihood={three} impact={impact3} bands={bands3} count={() => 0} />)
    expect(cells()[0]).toBeDisabled()
    expect(cells()[0]).not.toHaveAttribute('aria-pressed')
  })
})
