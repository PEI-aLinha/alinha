import { describe, expect, it } from 'vitest'
import type { FrameLink } from './frameLinks'
import { tabOrder } from './MobileTabBar'

const link = (to: string, mobileOrder?: number): FrameLink => ({ to, label: to, mobileOrder })

describe('mobile tab order (alinha#215)', () => {
  it('puts the entries with a mobile position first, in that order', () => {
    const menu = [link('/a'), link('/b', 20), link('/c', 10), link('/d')]
    expect(tabOrder(menu).map((l) => l.to)).toEqual(['/c', '/b', '/a', '/d'])
  })

  it('keeps the menu order for entries without one', () => {
    expect(tabOrder([link('/a'), link('/b'), link('/c')]).map((l) => l.to)).toEqual(['/a', '/b', '/c'])
  })

  it('does not change the menu it is given', () => {
    const menu = [link('/a'), link('/b', 1)]
    tabOrder(menu)
    expect(menu.map((l) => l.to)).toEqual(['/a', '/b'])
  })
})
