import { fireEvent, render, screen } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { AiUnavailableNotice } from './AiUnavailableNotice'

describe('AiUnavailableNotice', () => {
  it('alerts that the AI is unavailable and that the user can carry on', () => {
    render(<AiUnavailableNotice />)
    const notice = screen.getByRole('alert')
    expect(screen.queryByRole('status')).not.toBeInTheDocument()
    expect(notice).toHaveTextContent('Sugestões de IA indisponíveis')
    expect(notice).toHaveTextContent('Pode continuar')
    expect(screen.queryByRole('button')).not.toBeInTheDocument()
  })

  it('offers to try again when the page can', () => {
    const onRetry = vi.fn()
    render(<AiUnavailableNotice onRetry={onRetry} />)
    fireEvent.click(screen.getByRole('button', { name: 'Tentar de novo' }))
    expect(onRetry).toHaveBeenCalledOnce()
  })

  it('says a queued draft is on its way, with nothing to retry', () => {
    render(<AiUnavailableNotice state="pending" onRetry={vi.fn()} />)
    expect(screen.getByRole('status')).toHaveTextContent('Sugestões de IA em preparação')
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
    expect(screen.queryByRole('button')).not.toBeInTheDocument()
  })
})
