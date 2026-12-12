import { render, screen } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import { MessageBubble } from './MessageBubble'

describe('MessageBubble', () => {
  it('puts the person on the right with the label and no mark', () => {
    const { container } = render(<MessageBubble variant="user" label="Cliente">Olá</MessageBubble>)
    expect(screen.getByText('Cliente')).toBeInTheDocument()
    expect(screen.getByText('Olá')).toHaveClass('bg-paper-soft')
    expect(container.firstElementChild).toHaveClass('items-end')
  })

  it('shows the assistant with the «a» mark', () => {
    const { container } = render(<MessageBubble variant="assistant">Resposta</MessageBubble>)
    expect(container.querySelector('[aria-hidden]')).toHaveTextContent('a')
  })

  it('shows the team labelled, with a brand outline and the meta line', () => {
    render(<MessageBubble variant="consultant" label="Equipa" meta="10:00">Já lhe explico</MessageBubble>)
    expect(screen.getByText('Equipa')).toBeInTheDocument()
    expect(screen.getByText('Já lhe explico')).toHaveClass('border-brand')
    expect(screen.getByText('10:00')).toBeInTheDocument()
  })
})
