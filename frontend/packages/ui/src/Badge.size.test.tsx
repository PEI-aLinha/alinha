import { render, screen } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import { RiskBadge } from './Badge'

describe('Badge sizes', () => {
  it('uses the 13px body-small step of the type scale, never a 14px one (alinha#214)', () => {
    render(<RiskBadge level="high" size="lg" />)
    const badge = screen.getByText(/./, { selector: 'span' }).closest('span.rounded-full')
    expect(badge?.className).not.toContain('0.875rem')
    expect(badge).toHaveClass('text-[0.8125rem]')
  })
})
