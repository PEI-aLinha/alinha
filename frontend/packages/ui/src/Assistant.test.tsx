import type { components } from '@alinha/api-client'
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { LegalAssistant, type AssistantAnswer } from './Assistant'
import { ToastProvider } from './Toast'

const SOURCE = 'Decreto-Lei n.º 125/2025, artigo 27.º'
const OTHER_SOURCE = 'Regulamento 756/2026, anexo I'

const ANSWER: AssistantAnswer = {
  text: `Adote medidas técnicas e organizativas [${SOURCE}].`,
  sources: [SOURCE, OTHER_SOURCE],
  notAnswered: false,
  aiGenerated: true,
  generatedAt: '2026-12-02T10:00:00Z',
}

/** Opens the panel, types a question and sends it. */
function ask(onAsk: (question: string) => Promise<AssistantAnswer>, question = 'Que medidas técnicas tenho de tomar?') {
  render(<ToastProvider><LegalAssistant onAsk={onAsk} /></ToastProvider>)
  fireEvent.click(screen.getByRole('button', { name: 'Perguntar ao assistente' }))
  fireEvent.change(screen.getByLabelText('A sua pergunta'), { target: { value: question } })
  fireEvent.click(screen.getByRole('button', { name: 'Enviar' }))
}

describe('LegalAssistant', () => {
  it('shows the AI label and the sources of an answer', async () => {
    const onAsk = vi.fn(async () => ANSWER)
    ask(onAsk)

    expect(await screen.findByText(ANSWER.text)).toBeInTheDocument()
    expect(onAsk).toHaveBeenCalledWith('Que medidas técnicas tenho de tomar?')
    expect(screen.getByText(/Gerado por IA · apenas informativo/)).toBeInTheDocument()
    const sources = screen.getByRole('list', { name: 'Fontes da resposta' })
    expect(within(sources).getByText(SOURCE)).toBeInTheDocument()
    expect(within(sources).getByText(OTHER_SOURCE)).toBeInTheDocument()
  })

  it('warns not to type personal data before the question is sent', () => {
    // ADR 0011 accepts that names typed in the question are not redacted; the warning is the mitigation, so pin it.
    render(<ToastProvider><LegalAssistant onAsk={vi.fn(async () => ANSWER)} /></ToastProvider>)
    fireEvent.click(screen.getByRole('button', { name: 'Perguntar ao assistente' }))

    expect(screen.getByText('Não escreva dados pessoais (nomes, contactos, números de identificação).')).toBeInTheDocument()
  })

  it('shows the platform text and no sources when the answer is not answered, with no e-mail or copy action', async () => {
    ask(async () => ({
      ...ANSWER,
      text: 'Não tenho essa informação na legislação de referência da plataforma. Pode falar com a equipa de consultoria aqui no chat.',
      sources: [],
      notAnswered: true,
    }))

    expect(await screen.findByText(/falar com a equipa de consultoria aqui no chat/)).toBeInTheDocument()
    expect(screen.queryByRole('list', { name: 'Fontes da resposta' })).not.toBeInTheDocument()
    expect(screen.queryByRole('link', { name: 'Falar com a equipa de consultoria' })).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Falar com a equipa de consultoria' })).not.toBeInTheDocument()
  })

  it('keeps the panel usable when the call fails and shows what the backend said', async () => {
    ask(async () => {
      throw new Error('O assistente não está disponível de momento. Tente mais tarde ou fale com a equipa de consultoria.')
    })

    expect(await screen.findByText('O assistente não está disponível de momento. Tente mais tarde ou fale com a equipa de consultoria.')).toBeInTheDocument()
    expect(screen.getByLabelText('A sua pergunta')).toBeEnabled()
    expect(screen.getByRole('button', { name: 'Enviar' })).toBeEnabled()
  })

  it('falls back to a generic message when the failure carries none', async () => {
    ask(async () => {
      throw 'boom'
    })

    expect(await screen.findByText(/Não foi possível obter uma resposta agora/)).toBeInTheDocument()
  })

  it('disables the send button while a question is in flight', async () => {
    let release: (answer: AssistantAnswer) => void = () => {}
    ask(() => new Promise<AssistantAnswer>((resolve) => { release = resolve }))

    expect(screen.getByRole('button', { name: 'Enviar' })).toBeDisabled()

    await act(async () => { release(ANSWER) })

    await waitFor(() => expect(screen.getByRole('button', { name: 'Enviar' })).toBeEnabled())
  })

  it('keeps its answer type assignable to the contract’s', () => {
    // The panel keeps its own type (the design system imports nothing at runtime); this compile-time check fails when
    // the contract moves.
    const fromContract: components['schemas']['AssistantAnswer'] = ANSWER
    const fromPanel: AssistantAnswer = fromContract
    expect(fromPanel).toBe(ANSWER)
  })
})
