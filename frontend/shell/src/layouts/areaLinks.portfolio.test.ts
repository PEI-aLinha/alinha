import { describe, expect, it } from 'vitest'
import { areaLinks } from './areaLinks'
import { tabOrder } from './MobileTabBar'
import type { FrontendPlugin } from '@alinha/plugin-sdk'

describe('areaLinks, portfolio assistant (ADR 0028)', () => {
  it('lists «Assistente» in the portfolio for whoever may read the portfolio, whatever they may do in a conversation', () => {
    const can = (resource: string, action?: string) => resource === 'portfolio' && action === 'read'
    expect(areaLinks([], 'portfolio', can, '/portfolio').map((l) => [l.label, l.to])).toEqual([['Assistente', '/portfolio/assistant']])
  })

  it('leaves it out inside a client, where the client\'s own «Assistente» is the only one', () => {
    const can = () => true
    expect(areaLinks([], 'portfolio', can, '/portfolio', { assistant: false })).toEqual([])
    expect(areaLinks([], 'consultant', can, '/portfolio/acme').map((l) => l.to)).toEqual(['/portfolio/acme/assistant'])
  })

  it('leaves it out without portfolio:read, even with conversation:read', () => {
    const can = (resource: string) => resource === 'conversation'
    expect(areaLinks([], 'portfolio', can, '/portfolio')).toEqual([])
  })

  it('keeps the client area as it was: conversation:read, not portfolio:read', () => {
    const can = (resource: string) => resource === 'portfolio'
    expect(areaLinks([], 'consultant', can, '/portfolio/acme')).toEqual([])
    expect(areaLinks([], 'client', (r) => r === 'conversation', '/org/acme').map((l) => l.to)).toEqual(['/org/acme/assistant'])
  })

  it('flags «Assistente» with emphasis (data, not a label check) and no other entry', () => {
    const links = areaLinks([], 'client', () => true, '/org/acme')
    expect(links.filter((l) => l.emphasis === 'assistant').map((l) => l.to)).toEqual(['/org/acme/assistant'])
    expect(links.filter((l) => l.emphasis === undefined && l.to.endsWith('/assistant'))).toEqual([])
  })

  it('puts «Assistente» before every plugin entry, in the side menu and on the tab bar', () => {
    const plugin = {
      id: 'x', routes: [],
      nav: [
        { label: 'Início', path: 'home', area: 'client', order: 10, mobileOrder: 1 },
        { label: 'Ativos', path: 'assets', area: 'client', order: 20 },
      ],
    } as unknown as FrontendPlugin
    const links = areaLinks([plugin], 'client', () => true, '/org/acme')
    expect(links.map((l) => l.label)[0]).toBe('Assistente')
    expect(tabOrder(links).map((l) => l.label)[0]).toBe('Assistente')
  })
})
