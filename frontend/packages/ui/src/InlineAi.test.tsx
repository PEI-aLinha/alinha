import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { InlineAi } from './InlineAi'
import type { AssistantAnswer } from './Assistant'

afterEach(cleanup)

const answer = (over: Partial<AssistantAnswer> = {}): AssistantAnswer => ({
  text: 'Comece pelas **3 verificações** a falhar.', sources: [], notAnswered: false, aiGenerated: true,
  generatedAt: '2026-12-14T10:00:00Z', ...over,
})

describe('InlineAi', () => {
  it('asks only when the person clicks, with the question it was given', async () => {
    const onAsk = vi.fn(async () => answer())
    render(<InlineAi label="Resumir com IA" question="Resume o estado." onAsk={onAsk} />)
    expect(onAsk).not.toHaveBeenCalled()

    fireEvent.click(screen.getByRole('button', { name: 'Resumir com IA' }))

    await waitFor(() => expect(screen.getByText(/3 verificações/)).toBeTruthy())
    expect(onAsk).toHaveBeenCalledWith('Resume o estado.', undefined)
  })

  it('offers each extra question as its own button and asks only the one clicked', async () => {
    const onAsk = vi.fn(async () => answer())
    render(<InlineAi label="Primeira" question="q1" more={[{ label: 'Segunda', question: 'q2' }]} onAsk={onAsk} />)
    expect(screen.getByRole('button', { name: 'Primeira' })).toBeTruthy()

    fireEvent.click(screen.getByRole('button', { name: 'Segunda' }))

    await waitFor(() => expect(onAsk).toHaveBeenCalledWith('q2', undefined))
    expect(onAsk).toHaveBeenCalledTimes(1)
  })

  it('labels the answer as AI-generated and never as a decision', async () => {
    render(<InlineAi label="Resumir com IA" question="q" onAsk={async () => answer()} />)
    fireEvent.click(screen.getByRole('button', { name: 'Resumir com IA' }))

    await waitFor(() => expect(screen.getByText(/apenas informativo/)).toBeTruthy())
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

  it('says what it is doing while it waits, and keeps the button out of the way', async () => {
    let finish: (a: AssistantAnswer) => void = () => undefined
    render(<InlineAi label="Explicar" question="q" onAsk={() => new Promise<AssistantAnswer>((resolve) => { finish = resolve })} />)

    fireEvent.click(screen.getByRole('button', { name: 'Explicar' }))

    expect(await screen.findByText('A ler os dados da organização…')).toBeTruthy()
    expect(screen.getByRole('status').getAttribute('aria-busy')).toBe('true')
    expect(screen.queryByRole('button', { name: 'Explicar' })).toBeNull()
    finish(answer())
    await waitFor(() => expect(screen.getByText(/3 verificações/)).toBeTruthy())
  })

  it('shows each source as its own chip, under a label', async () => {
    render(<InlineAi label="Explicar" question="q" onAsk={async () => answer({ sources: ['NIS2 art. 21', 'Dados da organização: Riscos'] })} />)
    fireEvent.click(screen.getByRole('button', { name: 'Explicar' }))

    const list = await screen.findByRole('list', { name: 'Fontes da resposta' })
    expect(list.querySelectorAll('li')).toHaveLength(2)
  })

  describe('answering the AI and taking it to the chat', () => {
    const kept = (text: string) => answer({ text, conversationId: 'c-1' })

    it('lets the person answer right there, in the same conversation', async () => {
      const onAsk = vi.fn().mockResolvedValueOnce(kept('Primeira resposta.')).mockResolvedValueOnce(kept('Segunda resposta.'))
      render(<InlineAi label="Explicar" question="q" onAsk={onAsk} />)
      fireEvent.click(screen.getByRole('button', { name: 'Explicar' }))
      await waitFor(() => expect(screen.getByText('Primeira resposta.')).toBeTruthy())

      fireEvent.change(screen.getByLabelText('A sua pergunta'), { target: { value: 'E o que faço primeiro?' } })
      fireEvent.click(screen.getByRole('button', { name: 'Enviar pergunta' }))

      await waitFor(() => expect(screen.getByText('Segunda resposta.')).toBeTruthy())
      expect(onAsk).toHaveBeenLastCalledWith('E o que faço primeiro?', 'c-1')
      expect(screen.getByText('E o que faço primeiro?')).toBeTruthy()
      expect(screen.queryByText('Primeira resposta.')).toBeNull()
      expect((screen.getByLabelText('A sua pergunta') as HTMLInputElement).value).toBe('')
    })

    it('replaces the answer instead of stacking: the old one stays, dimmed, while the new one is awaited', async () => {
      let release: (a: AssistantAnswer) => void = () => undefined
      const second = new Promise<AssistantAnswer>((resolve) => { release = resolve })
      const onAsk = vi.fn().mockResolvedValueOnce(kept('Primeira resposta.')).mockReturnValueOnce(second)
      render(<InlineAi label="Explicar" question="q" onAsk={onAsk} />)
      fireEvent.click(screen.getByRole('button', { name: 'Explicar' }))
      await waitFor(() => expect(screen.getByText('Primeira resposta.')).toBeTruthy())

      fireEvent.change(screen.getByLabelText('A sua pergunta'), { target: { value: 'E depois?' } })
      fireEvent.click(screen.getByRole('button', { name: 'Enviar pergunta' }))

      const waiting = screen.getByText('Primeira resposta.').closest('.inline-ai-turn')
      expect(waiting?.className).toContain('inline-ai-turn-pending')
      expect(screen.getByText('A ler os dados da organização…')).toBeTruthy()
      release(kept('Segunda resposta.'))
      await waitFor(() => expect(screen.getByText('Segunda resposta.')).toBeTruthy())
      expect(screen.queryByText('Primeira resposta.')).toBeNull()
      expect(screen.queryByText('A ler os dados da organização…')).toBeNull()
    })

    it('offers no follow-up when the host keeps no conversation', async () => {
      render(<InlineAi label="Explicar" question="q" onAsk={async () => answer()} />)
      fireEvent.click(screen.getByRole('button', { name: 'Explicar' }))
      await waitFor(() => expect(screen.getByText(/3 verificações/)).toBeTruthy())

      expect(screen.queryByLabelText('A sua pergunta')).toBeNull()
      expect(screen.queryByRole('button', { name: 'Continuar no chat' })).toBeNull()
    })

    it('takes the conversation to the chat, closes the panel and does not discard it', async () => {
      const onContinue = vi.fn()
      const onDiscard = vi.fn()
      const { unmount } = render(<InlineAi label="Explicar" question="q" onAsk={async () => kept('Resposta.')} onContinue={onContinue} onDiscard={onDiscard} />)
      fireEvent.click(screen.getByRole('button', { name: 'Explicar' }))
      await waitFor(() => expect(screen.getByText('Resposta.')).toBeTruthy())

      fireEvent.click(screen.getByRole('button', { name: 'Continuar no chat' }))

      expect(onContinue).toHaveBeenCalledWith('c-1')
      expect(screen.queryByText('Resposta.')).toBeNull()
      unmount()
      expect(onDiscard).not.toHaveBeenCalled()
    })

    it('discards the kept conversation when the answer is closed, and when the page is left', async () => {
      const onDiscard = vi.fn()
      const { unmount } = render(<InlineAi label="Explicar" question="q" onAsk={async () => kept('Resposta.')} onDiscard={onDiscard} />)
      fireEvent.click(screen.getByRole('button', { name: 'Explicar' }))
      await waitFor(() => expect(screen.getByText('Resposta.')).toBeTruthy())

      fireEvent.click(screen.getByRole('button', { name: 'Fechar' }))
      expect(onDiscard).toHaveBeenCalledTimes(1)
      expect(onDiscard).toHaveBeenCalledWith('c-1')

      fireEvent.click(screen.getByRole('button', { name: 'Explicar' }))
      await waitFor(() => expect(screen.getByText('Resposta.')).toBeTruthy())
      unmount()
      expect(onDiscard).toHaveBeenCalledTimes(2)
    })

    it('keeps the answers it has when a follow-up fails, and shows the error beside them', async () => {
      const onAsk = vi.fn().mockResolvedValueOnce(kept('Primeira resposta.')).mockRejectedValueOnce(new Error('A IA está indisponível.'))
      render(<InlineAi label="Explicar" question="q" onAsk={onAsk} />)
      fireEvent.click(screen.getByRole('button', { name: 'Explicar' }))
      await waitFor(() => expect(screen.getByText('Primeira resposta.')).toBeTruthy())

      fireEvent.change(screen.getByLabelText('A sua pergunta'), { target: { value: 'E depois?' } })
      fireEvent.click(screen.getByRole('button', { name: 'Enviar pergunta' }))

      await waitFor(() => expect(screen.getByRole('alert').textContent).toContain('A IA está indisponível.'))
      expect(screen.getByText('Primeira resposta.')).toBeTruthy()
    })

    it('stops offering follow-ups after a few and points to the chat', async () => {
      const onAsk = vi.fn(async () => kept('Resposta.'))
      render(<InlineAi label="Explicar" question="q" onAsk={onAsk} onContinue={() => {}} />)
      fireEvent.click(screen.getByRole('button', { name: 'Explicar' }))
      await waitFor(() => expect(screen.getByText('Resposta.')).toBeTruthy())

      for (let i = 0; i < 4; i += 1) {
        fireEvent.change(screen.getByLabelText('A sua pergunta'), { target: { value: `pergunta ${i}` } })
        fireEvent.click(screen.getByRole('button', { name: 'Enviar pergunta' }))
        await waitFor(() => expect(screen.getByText(`pergunta ${i}`)).toBeTruthy())
        await waitFor(() => expect((screen.getByRole('status') as HTMLElement).getAttribute('aria-busy')).toBe('false'))
      }

      expect(screen.queryByLabelText('A sua pergunta')).toBeNull()
      expect(screen.getByText(/abra-a no chat/)).toBeTruthy()
    })
  })
})
