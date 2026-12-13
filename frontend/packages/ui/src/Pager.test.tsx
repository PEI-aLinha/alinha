import { fireEvent, render, renderHook, screen, act } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import { Pager, usePaged } from './Pager'

const items = Array.from({ length: 12 }, (_, i) => i)

describe('usePaged', () => {
  it('returns the first page and the page count', () => {
    const { result } = renderHook(() => usePaged(items, 5))
    expect(result.current.shown).toEqual([0, 1, 2, 3, 4])
    expect(result.current.pageCount).toBe(3)
  })

  it('moves between pages and stays inside the range', () => {
    const { result } = renderHook(() => usePaged(items, 5))
    act(() => result.current.setPage(2))
    expect(result.current.shown).toEqual([10, 11])
    act(() => result.current.setPage(9))
    expect(result.current.page).toBe(2)
  })

  it('falls back to the last page when the list shrinks', () => {
    const { result, rerender } = renderHook(({ list }) => usePaged(list, 5), { initialProps: { list: items } })
    act(() => result.current.setPage(2))
    rerender({ list: items.slice(0, 3) })
    expect(result.current.page).toBe(0)
    expect(result.current.shown).toEqual([0, 1, 2])
  })
})

describe('Pager', () => {
  it('shows the range and moves with the arrows', () => {
    let page = 0
    const { rerender } = render(<Pager page={page} pageSize={5} total={12} onPage={(p) => { page = p }} />)
    expect(screen.getByText('1–5 de 12')).toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: 'Página seguinte' }))
    expect(page).toBe(1)
    rerender(<Pager page={page} pageSize={5} total={12} onPage={() => {}} />)
    expect(screen.getByText('6–10 de 12')).toBeInTheDocument()
  })

  it('renders nothing when one page is enough', () => {
    render(<Pager page={0} pageSize={20} total={7} onPage={() => {}} />)
    expect(screen.queryByRole('navigation', { name: 'Páginas' })).not.toBeInTheDocument()
  })
})
