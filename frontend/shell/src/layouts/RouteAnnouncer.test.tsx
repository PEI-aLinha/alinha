import { afterEach, describe, expect, it } from 'vitest'
import { act, render, screen, waitFor } from '@testing-library/react'
import { createMemoryRouter, Link, Outlet, RouterProvider } from 'react-router'
import { RouteAnnouncer } from './RouteAnnouncer'

const page = (heading: string) => () => <main id="conteudo" tabIndex={-1}><h1>{heading}</h1><Link to="/org/acme/assessment">Avaliação</Link></main>

function renderAt(url: string, scope?: string) {
  const router = createMemoryRouter(
    [
      {
        element: <><RouteAnnouncer scope={scope} /><Outlet /></>,
        children: [
          { path: '/org/acme/dashboard', handle: { title: 'Início' }, Component: page('Início') },
          { path: '/org/acme/assessment', handle: { title: 'Avaliação' }, Component: page('Avaliação') },
          { path: '/org/acme/untitled', Component: page('Sem título') },
        ],
      },
    ],
    { initialEntries: [url] },
  )
  render(<RouterProvider router={router} />)
  return router
}

afterEach(() => {
  document.title = ''
})

describe('RouteAnnouncer', () => {
  it('sets the tab title to "<page> · <organization> · aLinha" (alinha#210)', async () => {
    renderAt('/org/acme/dashboard', 'Acme, Lda.')

    await waitFor(() => expect(document.title).toBe('Início · Acme, Lda. · aLinha'))
  })

  it('leaves out the organization when there is none', async () => {
    renderAt('/org/acme/dashboard')

    await waitFor(() => expect(document.title).toBe('Início · aLinha'))
  })

  it('uses the first heading when the route declares no title', async () => {
    renderAt('/org/acme/untitled')

    await waitFor(() => expect(document.title).toBe('Sem título · aLinha'))
  })

  it('does not steal focus when the first page opens', async () => {
    renderAt('/org/acme/dashboard')

    await waitFor(() => expect(document.title).toBe('Início · aLinha'))
    expect(screen.getByRole('heading', { name: 'Início' })).not.toHaveFocus()
    expect(screen.getByRole('status')).toBeEmptyDOMElement()
  })

  it('announces the new page and moves focus to its heading on navigation', async () => {
    const router = renderAt('/org/acme/dashboard', 'Acme, Lda.')
    await waitFor(() => expect(document.title).toBe('Início · Acme, Lda. · aLinha'))

    await act(() => router.navigate('/org/acme/assessment'))

    await waitFor(() => expect(document.title).toBe('Avaliação · Acme, Lda. · aLinha'))
    await waitFor(() => expect(screen.getByRole('status')).toHaveTextContent('Avaliação'))
    expect(screen.getByRole('heading', { name: 'Avaliação' })).toHaveFocus()
  })

  it('announces the page it opens, not the one it leaves, when the route has no title (review of #307)', async () => {
    const router = renderAt('/org/acme/dashboard')
    await waitFor(() => expect(document.title).toBe('Início · aLinha'))

    await act(() => router.navigate('/org/acme/untitled'))

    await waitFor(() => expect(screen.getByRole('status')).toHaveTextContent('Sem título'))
    expect(document.title).toBe('Sem título · aLinha')
    expect(screen.getByRole('heading', { name: 'Sem título' })).toHaveFocus()
  })
})
