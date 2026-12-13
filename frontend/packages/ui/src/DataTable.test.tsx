import { fireEvent, render, screen } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { createColumnHelper } from '@tanstack/react-table'
import { DataTable, type ColumnDef } from './DataTable'
import { PaneModeContext, PaneWidthContext } from './PaneMode'

interface Asset { id: string; name: string; owner: string }
const data: Asset[] = [
  { id: 'a', name: 'Servidor', owner: 'Rui' },
  { id: 'b', name: 'Portátil', owner: 'Ana' },
]
const columns: ColumnDef<Asset, unknown>[] = [
  { accessorKey: 'name', header: 'Nome' },
  { accessorKey: 'owner', header: 'Responsável', enableSorting: false, meta: { align: 'right', width: 120 } },
]

describe('DataTable', () => {
  it('is a table with a caption for screen readers', () => {
    render(<DataTable data={data} columns={columns} getRowId={(r) => r.id} caption="Ativos" />)
    expect(screen.getByRole('table', { name: 'Ativos' })).toBeInTheDocument()
    expect(screen.getAllByRole('row')).toHaveLength(3)
  })

  it('sorts by a column and says so with aria-sort', () => {
    render(<DataTable data={data} columns={columns} getRowId={(r) => r.id} caption="Ativos" />)
    fireEvent.click(screen.getByRole('button', { name: 'Nome' }))
    expect(screen.getByRole('columnheader', { name: 'Nome' })).toHaveAttribute('aria-sort', 'ascending')
    expect(screen.getAllByRole('row')[1]).toHaveTextContent('Portátil')
    fireEvent.click(screen.getByRole('button', { name: 'Nome' }))
    expect(screen.getByRole('columnheader', { name: 'Nome' })).toHaveAttribute('aria-sort', 'descending')
  })

  it('opens a row through one real button per row', () => {
    const onRowClick = vi.fn()
    render(<DataTable data={data} columns={columns} getRowId={(r) => r.id} caption="Ativos" onRowClick={onRowClick} rowLabel={(r) => `Abrir ${r.name}`} />)
    fireEvent.click(screen.getByRole('button', { name: 'Abrir Servidor' }))
    expect(onRowClick).toHaveBeenCalledWith(data[0])
  })

  it('selects rows one by one or all at once', () => {
    const onSelectedChange = vi.fn()
    const { rerender } = render(<DataTable data={data} columns={columns} getRowId={(r) => r.id} caption="Ativos" selected={[]} onSelectedChange={onSelectedChange} selectLabel={(r) => r.name} />)
    fireEvent.click(screen.getByRole('checkbox', { name: 'Selecionar Servidor' }))
    expect(onSelectedChange).toHaveBeenLastCalledWith(['a'])
    fireEvent.click(screen.getByRole('checkbox', { name: 'Selecionar todos' }))
    expect(onSelectedChange).toHaveBeenLastCalledWith(['a', 'b'])
    rerender(<DataTable data={data} columns={columns} getRowId={(r) => r.id} caption="Ativos" selected={['a', 'b']} onSelectedChange={onSelectedChange} />)
    fireEvent.click(screen.getByRole('checkbox', { name: 'Selecionar a' }))
    expect(onSelectedChange).toHaveBeenLastCalledWith(['b'])
    fireEvent.click(screen.getByRole('checkbox', { name: 'Selecionar todos' }))
    expect(onSelectedChange).toHaveBeenLastCalledWith([])
  })

  it('marks select-all as mixed when only some rows are selected', () => {
    render(<DataTable data={data} columns={columns} getRowId={(r) => r.id} caption="Ativos" selected={['a']} onSelectedChange={() => {}} />)
    const all = screen.getByRole('checkbox', { name: 'Selecionar todos' }) as HTMLInputElement
    expect(all.indeterminate).toBe(true)
    expect(all.checked).toBe(false)
  })

  it('select-all only adds or removes the rows shown now', () => {
    const onSelectedChange = vi.fn()
    const { rerender } = render(<DataTable data={data} columns={columns} getRowId={(r) => r.id} caption="Ativos" selected={['hidden']} onSelectedChange={onSelectedChange} />)
    fireEvent.click(screen.getByRole('checkbox', { name: 'Selecionar todos' }))
    expect(onSelectedChange).toHaveBeenLastCalledWith(['hidden', 'a', 'b'])
    rerender(<DataTable data={data} columns={columns} getRowId={(r) => r.id} caption="Ativos" selected={['hidden', 'a', 'b']} onSelectedChange={onSelectedChange} />)
    fireEvent.click(screen.getByRole('checkbox', { name: 'Selecionar todos' }))
    expect(onSelectedChange).toHaveBeenLastCalledWith(['hidden'])
  })

  it('lets rows be selected in the card view too', () => {
    const onSelectedChange = vi.fn()
    render(<DataTable data={data} columns={columns} getRowId={(r) => r.id} caption="Ativos" renderCard={(r) => r.name} selected={[]} onSelectedChange={onSelectedChange} selectLabel={(r) => r.name} />)
    // One checkbox in the table and one in the card list; CSS shows only one of them per screen size.
    const [, inCard] = screen.getAllByRole('checkbox', { name: 'Selecionar Portátil' })
    expect(inCard.closest('li')).not.toBeNull()
    fireEvent.click(inCard)
    expect(onSelectedChange).toHaveBeenLastCalledWith(['b'])
  })

  it('accepts columns from createColumnHelper', () => {
    const h = createColumnHelper<{ id: string; name: string; score: number }>()
    const helperColumns = [h.accessor('name', { header: 'Nome' }), h.accessor('score', { header: 'Pontuação' })]
    render(<DataTable data={[{ id: 'x', name: 'Servidor', score: 3 }]} columns={helperColumns} getRowId={(r) => r.id} caption="Ativos" />)
    expect(screen.getByRole('columnheader', { name: 'Pontuação' })).toBeInTheDocument()
  })

  it('shows cards for small screens, the empty state and the footer', () => {
    const onRowClick = vi.fn()
    const { rerender } = render(<DataTable data={data} columns={columns} getRowId={(r) => r.id} caption="Ativos" renderCard={(r) => r.name} cardsBelow="xl" onRowClick={onRowClick} footer={<p>2 ativos</p>} />)
    fireEvent.click(screen.getByRole('button', { name: 'Portátil' }))
    expect(onRowClick).toHaveBeenCalledWith(data[1])
    expect(screen.getByText('2 ativos')).toBeInTheDocument()
    rerender(<DataTable data={[]} columns={columns} getRowId={(r) => r.id} caption="Ativos" renderCard={(r) => r.name} empty={<p>Sem ativos</p>} />)
    expect(screen.getByText('Sem ativos')).toBeInTheDocument()
  })

  describe('pagination', () => {
    const many: Asset[] = Array.from({ length: 45 }, (_, i) => ({ id: `r${i}`, name: `Ativo ${String(i).padStart(2, '0')}`, owner: 'Rui' }))

    it('shows only one page of rows when pageSize is set, with the range and the total', () => {
      render(<DataTable data={many} columns={columns} getRowId={(r) => r.id} caption="Ativos" pageSize={20} />)
      expect(screen.getAllByRole('row')).toHaveLength(21)
      expect(screen.getByText('1–20 de 45')).toBeInTheDocument()
      expect(screen.getByRole('button', { name: 'Página anterior' })).toBeDisabled()
    })

    it('moves to the next and last page', () => {
      render(<DataTable data={many} columns={columns} getRowId={(r) => r.id} caption="Ativos" pageSize={20} />)
      fireEvent.click(screen.getByRole('button', { name: 'Página seguinte' }))
      expect(screen.getByText('21–40 de 45')).toBeInTheDocument()
      fireEvent.click(screen.getByRole('button', { name: 'Página seguinte' }))
      expect(screen.getByText('41–45 de 45')).toBeInTheDocument()
      expect(screen.getAllByRole('row')).toHaveLength(6)
      expect(screen.getByRole('button', { name: 'Página seguinte' })).toBeDisabled()
    })

    it('goes back to the first page when the data shrinks below the current page', () => {
      const { rerender } = render(<DataTable data={many} columns={columns} getRowId={(r) => r.id} caption="Ativos" pageSize={20} />)
      fireEvent.click(screen.getByRole('button', { name: 'Página seguinte' }))
      fireEvent.click(screen.getByRole('button', { name: 'Página seguinte' }))
      rerender(<DataTable data={many.slice(0, 5)} columns={columns} getRowId={(r) => r.id} caption="Ativos" pageSize={20} />)
      expect(screen.getAllByRole('row')).toHaveLength(6)
      expect(screen.queryByRole('button', { name: 'Página seguinte' })).not.toBeInTheDocument()
    })

    it('has no pager when everything fits on one page or pageSize is not set', () => {
      const { rerender } = render(<DataTable data={data} columns={columns} getRowId={(r) => r.id} caption="Ativos" pageSize={20} />)
      expect(screen.queryByRole('navigation', { name: 'Páginas' })).not.toBeInTheDocument()
      rerender(<DataTable data={many} columns={columns} getRowId={(r) => r.id} caption="Ativos" />)
      expect(screen.getAllByRole('row')).toHaveLength(46)
    })

    it('"Selecionar todos" only reaches the rows of the current page', () => {
      const onSelectedChange = vi.fn()
      render(<DataTable data={many} columns={columns} getRowId={(r) => r.id} caption="Ativos" pageSize={20} selected={[]} onSelectedChange={onSelectedChange} />)
      fireEvent.click(screen.getByRole('checkbox', { name: 'Selecionar todos' }))
      expect(onSelectedChange.mock.calls[0][0]).toHaveLength(20)
    })
  })
})

describe('DataTable beside the chat', () => {
  interface Wide { id: string; name: string; owner: string; level: string; due: string }
  const wide: Wide[] = [{ id: 'a', name: 'Servidor', owner: 'Rui', level: 'Alto', due: '2026-12-31' }]
  const wideColumns: ColumnDef<Wide, unknown>[] = [
    { accessorKey: 'name', header: 'Nome' }, { accessorKey: 'owner', header: 'Responsável' },
    { accessorKey: 'level', header: 'Nível' }, { accessorKey: 'due', header: 'Prazo' },
  ]
  const inPane = (width: number) => render(
    <PaneModeContext.Provider value><PaneWidthContext.Provider value={width}>
      <DataTable data={wide} columns={wideColumns} getRowId={(r) => r.id} caption="Ativos" />
    </PaneWidthContext.Provider></PaneModeContext.Provider>,
  )

  it('is a list of cards in a narrow pane: the title and two fields, the rest behind «Ver mais»', () => {
    inPane(480)
    const card = screen.getByRole('listitem')
    expect(card).toHaveTextContent('Servidor')
    expect(card).toHaveTextContent('Responsável')
    expect(card).toHaveTextContent('Nível')
    expect(card.querySelector('details')).toHaveTextContent('Prazo')
    expect(screen.getByRole('table', { name: 'Ativos', hidden: true })).toHaveClass('hidden')
  })

  it('stays a table in a pane wide enough for it', () => {
    inPane(900)
    expect(screen.getByRole('table', { name: 'Ativos' })).not.toHaveClass('hidden')
    expect(screen.queryByRole('listitem')).toBeNull()
  })
})
