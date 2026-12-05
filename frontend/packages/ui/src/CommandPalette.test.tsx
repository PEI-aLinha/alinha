import { fireEvent, render, screen } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { CommandPalette, matchesQuery, type PaletteEntry } from './CommandPalette'

const ENTRIES: PaletteEntry[] = [
  { id: 'a', label: 'Ativos', group: 'Ir para' },
  { id: 'r', label: 'Riscos', group: 'Ir para' },
  { id: 'a1', label: 'Servidor de ficheiros', hint: 'Ativo', group: 'Ativos', content: true },
]

function setup(onSelect = vi.fn()) {
  render(<CommandPalette open onOpenChange={() => {}} entries={ENTRIES} onSelect={onSelect} modifier="Ctrl" />)
  return { onSelect }
}

describe('matchesQuery', () => {
  it('ignores accents and the order of the words', () => {
    expect(matchesQuery('Âmbito · Componentes Águeda', 'agueda ambito')).toBe(true)
    expect(matchesQuery('Riscos', 'ativos')).toBe(false)
  })
})

describe('CommandPalette', () => {
  it('focuses the input and lists only pages until something is typed', () => {
    setup()
    expect(screen.getByRole('combobox', { name: 'Procurar' })).toHaveFocus()
    expect(screen.getAllByRole('option').map((o) => o.textContent)).toEqual(['Ativos', 'Riscos'])
  })

  it('finds content once something is typed, and its options are not tab stops', () => {
    setup()
    fireEvent.change(screen.getByRole('combobox'), { target: { value: 'servidor' } })
    const option = screen.getByRole('option', { name: /Servidor de ficheiros/ })
    expect(option).toHaveAttribute('tabindex', '-1')
    expect(option).toHaveAttribute('aria-selected', 'true')
  })

  it('moves with the arrow keys and opens the selected entry with Enter', () => {
    const { onSelect } = setup()
    const input = screen.getByRole('combobox')
    fireEvent.keyDown(input, { key: 'ArrowDown' })
    fireEvent.keyDown(input, { key: 'Enter' })
    expect(onSelect).toHaveBeenCalledWith(ENTRIES[1])
  })

  it('says so when nothing matches', () => {
    setup()
    fireEvent.change(screen.getByRole('combobox'), { target: { value: 'zzz' } })
    expect(screen.getByText(/Nada encontrado/)).toBeInTheDocument()
  })
})
