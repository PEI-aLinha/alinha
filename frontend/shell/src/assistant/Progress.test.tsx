import { describe, expect, it } from 'vitest'
import { render, screen, within } from '@testing-library/react'
import { MAX_VISIBLE_DONE, Progress } from './Progress'

describe('Progress', () => {
  it('says «A pensar…» when there is no stage yet', () => {
    render(<Progress stage={null} />)
    expect(screen.getByText('A pensar…')).toBeInTheDocument()
  })

  it('shows the orb and the flowing text in the neutral state too, as the only live status', () => {
    render(<Progress stage={null} />)
    expect(screen.getByTestId('ai-orb')).toBeInTheDocument()
    expect(screen.getByText('A pensar…')).toHaveClass('shimmer-text')
    expect(screen.getAllByRole('status')).toHaveLength(1)
  })

  it('shows the last finished steps and counts the older ones', () => {
    const done = ['a', 'b', 'c', 'd', 'e']
    render(<Progress stage="drafting" done={done} />)
    const list = screen.getByRole('list', { name: 'Passos concluídos' })
    expect(within(list).getAllByRole('listitem')).toHaveLength(MAX_VISIBLE_DONE + 1)
    expect(within(list).getByText('+2 passos')).toBeInTheDocument()
    expect(within(list).queryByText('a')).not.toBeInTheDocument()
    expect(within(list).getByText('e')).toBeInTheDocument()
    expect(screen.getByText('A redigir a resposta…')).toBeInTheDocument()
  })
})
