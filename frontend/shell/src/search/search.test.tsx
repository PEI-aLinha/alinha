import { act, renderHook, screen } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import { matchesQuery } from '@alinha/ui'
import { entryPath, organizationBase } from './CommandMenu'
import { searchGlossary } from './glossary'
import { guidesFor } from './howTo'
import { useCommandMenu } from './useCommandMenu'

function press(key: string, init: KeyboardEventInit = {}) {
  window.dispatchEvent(new KeyboardEvent('keydown', { key, ctrlKey: true, ...init }))
}

describe('useCommandMenu', () => {
  it('opens and closes with Ctrl+K', () => {
    const { result } = renderHook(() => useCommandMenu())
    act(() => press('k'))
    expect(result.current.open).toBe(true)
    act(() => press('K'))
    expect(result.current.open).toBe(false)
  })

  it('ignores K alone', () => {
    const { result } = renderHook(() => useCommandMenu())
    act(() => press('k', { ctrlKey: false }))
    expect(result.current.open).toBe(false)
  })

  it('does not open over another dialog', () => {
    const dialog = document.createElement('div')
    dialog.setAttribute('role', 'dialog')
    document.body.append(dialog)
    const { result } = renderHook(() => useCommandMenu())
    act(() => press('k'))
    expect(result.current.open).toBe(false)
    dialog.remove()
    expect(screen.queryByRole('dialog')).toBeNull()
  })
})

describe('organizationBase and entryPath', () => {
  it('finds the organization of the page on screen', () => {
    expect(organizationBase('/org/acme/risks')).toBe('/org/acme')
    expect(organizationBase('/portfolio/acme/assets')).toBe('/portfolio/acme')
    expect(organizationBase('/portfolio')).toBeNull()
  })

  it('joins the base and a plugin path with a query', () => {
    expect(entryPath('/org/acme', 'risks?risk=7')).toBe('/org/acme/risks?risk=7')
    expect(entryPath('/org/acme', '/assets')).toBe('/org/acme/assets')
  })
})

describe('glossary and how-to', () => {
  it('finds a term without accents', () => {
    expect(searchGlossary('avaliacao', matchesQuery).map((e) => e.term)).toContain('Avaliação')
  })

  it('lists every term, sorted, for an empty query', () => {
    const terms = searchGlossary('', matchesQuery).map((e) => e.term)
    expect(terms).toEqual([...terms].sort((a, b) => a.localeCompare(b, 'pt')))
  })

  it('gives each role its own guides', () => {
    expect(guidesFor(['consultant'])[0]?.[0]).toMatch(/cliente/)
    expect(guidesFor(['responsible'])[0]?.[0]).toMatch(/avaliação/)
    expect(guidesFor(['registrant'])).toEqual([])
  })
})
