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
/** The matrix is read-only (no `onSelect`) in these: its cells are plain table cells. */
const readOnlyCells = () => screen.getAllByRole('cell').filter((c) => c.querySelector('[data-level]'))
const readOnlyCell = (name: string | RegExp) => screen.getByText(name).closest('[data-level]') as HTMLElement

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
    expect(readOnlyCells()).toHaveLength(9)
    const rows = screen.getAllByRole('rowheader').map((h) => h.textContent)
    expect(rows).toEqual(['Alta', 'Média', 'Baixa'])
    // First cell: highest likelihood, lowest impact.
    expect(readOnlyCells()[0]).toHaveTextContent('Probabilidade Alta, impacto Baixo: nível Médio, 0 riscos')
  })

  it('renders a 5×5 configuration without code changes', () => {
    render(<RiskMatrix likelihood={five('P')} impact={five('I')} bands={bands5} count={(l, i) => (l === 5 && i === 5 ? 2 : 0)} />)
    expect(readOnlyCells()).toHaveLength(25)
    expect(readOnlyCell('Probabilidade P5, impacto I5: nível Alto, 2 riscos')).toHaveAttribute('data-level', 'high')
  })

  it('colours each cell with the level of its band, and a neutral cell when no band holds the score', () => {
    render(<RiskMatrix likelihood={three} impact={impact3} bands={bands3.filter((b) => b.level !== 'medium')} count={() => 1} />)
    const cell = (l: string, i: string) => readOnlyCell(new RegExp(`^Probabilidade ${l}, impacto ${i}:`))
    expect(cell('Alta', 'Alto')).toHaveClass('bg-risk-high')
    expect(cell('Baixa', 'Baixo')).toHaveClass('bg-risk-low')
    expect(cell('Média', 'Médio')).toHaveAttribute('data-level', 'none')
    expect(cell('Média', 'Médio')).toHaveTextContent('Probabilidade Média, impacto Médio: nível sem nível, 1 risco')
  })

  it('dims an empty cell through its background, never through the opacity of its text', () => {
    render(<RiskMatrix likelihood={three} impact={impact3} bands={bands3} count={(l, i) => (l === 3 && i === 3 ? 1 : 0)} />)
    const empty = readOnlyCell(/^Probabilidade Baixa, impacto Baixo:/)
    expect(empty).toHaveClass('bg-paper-deep', 'text-ink-soft')
    expect(empty).not.toHaveClass('bg-risk-low')
    expect(empty.innerHTML).not.toContain('opacity-')
    expect(empty).not.toHaveClass('opacity-55')
    expect(readOnlyCell(/^Probabilidade Alta, impacto Alto:/)).toHaveClass('bg-risk-high')
  })

  it('keeps the level word on a coloured cell at full opacity', () => {
    render(<RiskMatrix likelihood={three} impact={impact3} bands={bands3} count={() => 1} />)
    expect(readOnlyCells().filter((c) => c.innerHTML.includes('opacity-'))).toEqual([])
  })

  it('sets the likelihood column width on a colgroup, which fixed table layout reads', () => {
    const { container } = render(<RiskMatrix likelihood={three} impact={impact3} bands={bands3} count={() => 0} />)
    const cols = container.querySelectorAll('colgroup col')
    expect(cols).toHaveLength(1 + impact3.length)
    expect(cols[0]).toHaveClass('w-16')
  })

  it('shows the count and the level word', () => {
    render(<RiskMatrix likelihood={three} impact={impact3} bands={bands3} count={() => 3} />)
    expect(within(readOnlyCells()[0]).getByText('Médio')).toBeInTheDocument()
    expect(within(readOnlyCells()[0]).getByText('3')).toBeInTheDocument()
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

  it('has no buttons without onSelect, and still reads each cell', () => {
    render(<RiskMatrix likelihood={three} impact={impact3} bands={bands3} count={() => 0} />)
    expect(screen.queryByRole('button')).not.toBeInTheDocument()
    expect(screen.getByText('Probabilidade Alta, impacto Alto: nível Alto, 0 riscos')).toBeInTheDocument()
  })
})
