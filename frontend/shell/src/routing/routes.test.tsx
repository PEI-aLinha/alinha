import { StrictMode } from 'react'
import { afterEach, describe, expect, it } from 'vitest'
import { render, screen } from '@testing-library/react'
import { MemoryRouter, Route, Routes, useLocation } from 'react-router'
import { definePlugin, rememberReturnPath, type FrontendPlugin } from '@alinha/plugin-sdk'
import { checkPortfolioRoutes, firstOnboardingPath, ResumeRedirect } from './routes'

const Page = () => null
const withOnboarding = (onboarding: FrontendPlugin['routes']['onboarding']) =>
  [definePlugin({ id: 'p', name: 'P', routes: { onboarding } })]

describe('firstOnboardingPath', () => {
  it('finds a top-level page', () => {
    expect(firstOnboardingPath(withOnboarding([{ path: 'organization', Component: Page }]))).toBe('organization')
  })

  it('looks inside a pathless layout route', () => {
    const routes = [{ Component: Page, children: [{ path: 'organization', Component: Page }] }]
    expect(firstOnboardingPath(withOnboarding(routes))).toBe('organization')
  })

  it('stops at a route whose index child shows a page', () => {
    const routes = [{ path: 'organization', children: [{ index: true, Component: Page }, { path: 'start', Component: Page }] }]
    expect(firstOnboardingPath(withOnboarding(routes))).toBe('organization')
  })

  it('joins nested paths when the parent has no index page', () => {
    const routes = [{ path: 'organization', Component: Page, children: [{ path: ':step', Component: Page }, { path: 'start', Component: Page }] }]
    expect(firstOnboardingPath(withOnboarding(routes))).toBe('organization/start')
  })

  it('joins nested paths across a pathless layout route', () => {
    const routes = [{ path: 'organization', children: [{ Component: Page, children: [{ path: 'start', Component: Page }] }] }]
    expect(firstOnboardingPath(withOnboarding(routes))).toBe('organization/start')
  })

  it('skips a parent whose children have no static page', () => {
    const routes = [
      { path: 'organization', children: [{ path: ':step', Component: Page }] },
      { path: 'profile', Component: Page },
    ]
    expect(firstOnboardingPath(withOnboarding(routes))).toBe('profile')
  })

  it('skips dynamic segments and splats, which have no value to put in the address', () => {
    const routes = [
      { path: 'organization/:step', Component: Page },
      { path: 'files/*', Component: Page },
      { path: 'welcome', Component: Page },
    ]
    expect(firstOnboardingPath(withOnboarding(routes))).toBe('welcome')
  })

  it('is undefined when there is no static page', () => {
    expect(firstOnboardingPath(withOnboarding([{ path: ':id', Component: Page }]))).toBeUndefined()
    expect(firstOnboardingPath([])).toBeUndefined()
  })
})

describe('checkPortfolioRoutes', () => {
  const withPortfolio = (portfolio: FrontendPlugin['routes']['portfolio']) =>
    [definePlugin({ id: 'p', name: 'P', routes: { portfolio } })]

  it('accepts a fixed first segment, with anything after it', () => {
    expect(() => checkPortfolioRoutes(withPortfolio([
      { path: 'overview', Component: Page },
      { path: 'reports/:id', Component: Page },
      { path: '/alerts', Component: Page },
    ]))).not.toThrow()
    expect(() => checkPortfolioRoutes([definePlugin({ id: 'q', name: 'Q', routes: {} })])).not.toThrow()
  })

  it('reserves the shell\'s own assistant page, so no plugin takes it (ADR 0028)', () => {
    expect(() => checkPortfolioRoutes(withPortfolio([{ path: 'assistant/x', Component: Page }]))).toThrow(/reserved.*ADR 0028/)
  })

  it.each([
    ['an index route, which would replace the client list', { index: true, Component: Page }],
    ['a dynamic first segment, which would swallow every client', { path: ':id', Component: Page }],
    ['a splat, which would swallow every client', { path: '*', Component: Page }],
    ['a route with no path', { Component: Page, children: [{ path: 'x', Component: Page }] }],
  ])('refuses %s, naming the plugin', (_why, route) => {
    expect(() => checkPortfolioRoutes(withPortfolio([route]))).toThrow(/Plugin "p".*ADR 0006/)
  })
})

describe('ResumeRedirect', () => {
  const at = (url: string, strict = false) => {
    const tree = (
      <MemoryRouter initialEntries={[url]}>
        <Routes>
          <Route path="/resume" element={<ResumeRedirect />} />
          <Route path="*" element={<LocationProbe />} />
        </Routes>
      </MemoryRouter>
    )
    return render(strict ? <StrictMode>{tree}</StrictMode> : tree)
  }

  function LocationProbe() {
    const { pathname, search } = useLocation()
    return <p>{`${pathname}${search}`}</p>
  }

  afterEach(() => sessionStorage.clear())

  it('goes back to the remembered page with the query string', () => {
    rememberReturnPath('/org/acme/integrations/code-repository')
    at('/resume?installation_id=7&state=abc')
    expect(screen.getByText('/org/acme/integrations/code-repository?installation_id=7&state=abc')).toBeInTheDocument()
  })

  it('goes back to the remembered page under StrictMode, which renders twice in development', () => {
    rememberReturnPath('/org/acme/integrations/code-repository')
    at('/resume?installation_id=7', true)
    expect(screen.getByText('/org/acme/integrations/code-repository?installation_id=7')).toBeInTheDocument()
    expect(sessionStorage.length).toBe(0)
  })

  it('goes home without a remembered page', () => {
    at('/resume?installation_id=7')
    expect(screen.getByText('/')).toBeInTheDocument()
  })
})

describe('assistant route titles', () => {
  const titles = (routes: readonly import('react-router').RouteObject[]): Record<string, unknown> => {
    const found: Record<string, unknown> = {}
    const walk = (list: readonly import('react-router').RouteObject[]) => list.forEach((r) => {
      if (r.path?.startsWith('assistant') && (r.handle as { title?: string } | undefined)?.title) {
        found[`${r.path}#${Object.keys(found).length}`] = (r.handle as { title: string }).title
      }
      if (r.children) walk(r.children)
    })
    walk(routes)
    return found
  }

  it('titles the portfolio assistant «Assistente da carteira» and the client one «Assistente»', async () => {
    const { createRoutes } = await import('./routes')
    expect(Object.values(titles(createRoutes([])))).toEqual(expect.arrayContaining(['Assistente', 'Assistente da carteira']))
  })
})
