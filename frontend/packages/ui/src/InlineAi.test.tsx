import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { InlineAi } from './InlineAi'
import type { AssistantAnswer } from './Assistant'

afterEach(cleanup)

const answer = (over: Partial<AssistantAnswer> = {}): AssistantAnswer => ({
  text: 'Comece pelas **3 verificações** a falhar.', sources: [], notAnswered: false, aiGenerated: true,
  generatedAt: '2026-12-14T10:00:00Z', consultantEmail: null, ...over,
})

describe('InlineAi', () => {
  it('asks only when the person clicks, with the question it was given', async () => {
    const onAsk = vi.fn(async () => answer())
    render(<InlineAi label="Resumir com IA" question="Resume o estado." onAsk={onAsk} />)
    expect(onAsk).not.toHaveBeenCalled()

    fireEvent.click(screen.getByRole('button', { name: 'Resumir com IA' }))

    await waitFor(() => expect(screen.getByText(/3 verificações/)).toBeTruthy())
    expect(onAsk).toHaveBeenCalledWith('Resume o estado.')
  })

  it('labels the answer as AI-generated and never as a decision', async () => {
    render(<InlineAi label="Resumir com IA" question="q" onAsk={async () => answer()} />)
    fireEvent.click(screen.getByRole('button', { name: 'Resumir com IA' }))

    await waitFor(() => expect(screen.getByText(/gerado por IA|Gerado por IA|IA/i)).toBeTruthy())
    expect(screen.getByText(/A decisão é sua|não altera/i)).toBeTruthy()
  })

  it('lists the sources the answer used', async () => {
    render(<InlineAi label="Explicar" question="q" onAsk={async () => answer({ sources: ['NIS2 art. 21'] })} />)
    fireEvent.click(screen.getByRole('button', { name: 'Explicar' }))

    await waitFor(() => expect(screen.getByText('NIS2 art. 21')).toBeTruthy())
  })

  it('says so when the assistant has no answer, and offers a retry', async () => {
    render(<InlineAi label="Explicar" question="q" onAsk={async () => answer({ notAnswered: true, text: '' })} />)
    fireEvent.click(screen.getByRole('button', { name: 'Explicar' }))

    await waitFor(() => expect(screen.getByText(/Não foi possível responder/)).toBeTruthy())
  })

  it('shows the error and lets the person try again', async () => {
    const onAsk = vi.fn().mockRejectedValueOnce(new Error('A IA está indisponível.')).mockResolvedValueOnce(answer())
    render(<InlineAi label="Explicar" question="q" onAsk={onAsk} />)
    fireEvent.click(screen.getByRole('button', { name: 'Explicar' }))
    await waitFor(() => expect(screen.getByRole('alert').textContent).toContain('A IA está indisponível.'))

    fireEvent.click(screen.getByRole('button', { name: 'Tentar de novo' }))

    await waitFor(() => expect(screen.getByText(/3 verificações/)).toBeTruthy())
  })

  it('lets the person hide the answer', async () => {
    render(<InlineAi label="Explicar" question="q" onAsk={async () => answer()} />)
    fireEvent.click(screen.getByRole('button', { name: 'Explicar' }))
    await waitFor(() => expect(screen.getByText(/3 verificações/)).toBeTruthy())

    fireEvent.click(screen.getByRole('button', { name: 'Fechar' }))

    expect(screen.queryByText(/3 verificações/)).toBeNull()
  })

  it('keeps the button disabled while the page says so', () => {
    render(<InlineAi label="Explicar" question="" disabled onAsk={async () => answer()} />)
    expect((screen.getByRole('button', { name: 'Explicar' }) as HTMLButtonElement).disabled).toBe(true)
  })
})
