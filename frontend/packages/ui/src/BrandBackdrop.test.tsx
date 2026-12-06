import { render } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { BrandBackdrop } from './BrandBackdrop'

vi.mock('./BrandParticles', () => ({
  default: ({ color }: { color: string }) => <div data-testid="particles" data-color={color} />,
}))

function mockReducedMotion(reduced: boolean) {
  vi.stubGlobal('matchMedia', (query: string) => ({
    matches: reduced && query.includes('reduce'),
    media: query,
    addEventListener: vi.fn(),
    removeEventListener: vi.fn(),
  }))
}

afterEach(() => vi.unstubAllGlobals())

describe('BrandBackdrop', () => {
  it('draws the still network when the person asked for reduced motion', () => {
    // Arrange
    mockReducedMotion(true)

    // Act
    const { container, queryByTestId } = render(<BrandBackdrop color="#ffffff" />)

    // Assert
    expect(container.querySelector('svg[aria-hidden]')).toBeInTheDocument()
    expect(queryByTestId('particles')).not.toBeInTheDocument()
  })

  it('draws the still network where matchMedia does not exist (tests, old browsers)', () => {
    // Arrange
    vi.stubGlobal('matchMedia', undefined)

    // Act
    const { container, queryByTestId } = render(<BrandBackdrop color="#ffffff" />)

    // Assert
    expect(container.querySelector('svg[aria-hidden]')).toBeInTheDocument()
    expect(queryByTestId('particles')).not.toBeInTheDocument()
  })

  it('animates the particles in the given colour otherwise', async () => {
    // Arrange
    mockReducedMotion(false)

    // Act
    const { findByTestId } = render(<BrandBackdrop color="#0d1716" />)

    // Assert
    expect(await findByTestId('particles')).toHaveAttribute('data-color', '#0d1716')
  })
})
