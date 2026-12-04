import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { LegalAssistant, type AssistantAnswer } from './Assistant'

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
  render(<LegalAssistant onAsk={onAsk} />)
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
    render(<LegalAssistant onAsk={vi.fn(async () => ANSWER)} />)
    fireEvent.click(screen.getByRole('button', { name: 'Perguntar ao assistente' }))

    expect(screen.getByText('Não escreva dados pessoais (nomes, contactos, números de identificação).')).toBeInTheDocument()
  })

  it('offers the consultant action when the answer is not answered', async () => {
    ask(async () => ({
      ...ANSWER,
      text: 'Não tenho essa informação na legislação de referência da plataforma. Pergunte ao seu consultor.',
      sources: [],
      notAnswered: true,
      consultantEmail: 'consultor@exemplo.pt',
    }))

    const link = await screen.findByRole('link', { name: 'Perguntar ao consultor' })
    expect(link).toHaveAttribute('href', expect.stringMatching(/^mailto:consultor@exemplo\.pt\?/))
    expect(link.getAttribute('href')).toContain(encodeURIComponent('Que medidas técnicas tenho de tomar?'))
    expect(screen.queryByRole('list', { name: 'Fontes da resposta' })).not.toBeInTheDocument()
  })

  it('keeps the panel usable when the call fails and shows what the backend said', async () => {
    ask(async () => {
      throw new Error('O assistente não está disponível de momento. Tente mais tarde ou pergunte ao seu consultor.')
    })

    expect(await screen.findByText('O assistente não está disponível de momento. Tente mais tarde ou pergunte ao seu consultor.')).toBeInTheDocument()
    expect(screen.getByLabelText('A sua pergunta')).toBeEnabled()
    expect(screen.getByRole('button', { name: 'Enviar' })).toBeEnabled()
  })

  it('falls back to a generic message when the failure carries none', async () => {
    ask(async () => {
      throw 'boom'
    })

    expect(await screen.findByText(/Não foi possível obter uma resposta agora/)).toBeInTheDocument()
  })

  it('the consultant action uses the question that was answered, not what the box says afterwards', async () => {
    ask(async () => ({
      ...ANSWER,
      sources: [],
      notAnswered: true,
      consultantEmail: 'consultor@exemplo.pt',
    }), 'Qual é o prazo de notificação?')
    expect(await screen.findByRole('link', { name: 'Perguntar ao consultor' })).toBeInTheDocument()

    fireEvent.change(screen.getByLabelText('A sua pergunta'), { target: { value: 'Outra coisa entretanto.' } })

    const href = screen.getByRole('link', { name: 'Perguntar ao consultor' }).getAttribute('href')!
    expect(href).toContain(encodeURIComponent('Qual é o prazo de notificação?'))
    expect(href).not.toContain(encodeURIComponent('Outra coisa entretanto.'))
  })

  it('disables the send button while a question is in flight', async () => {
    let release: (answer: AssistantAnswer) => void = () => {}
    ask(() => new Promise<AssistantAnswer>((resolve) => { release = resolve }))

    expect(screen.getByRole('button', { name: 'Enviar' })).toBeDisabled()

    await act(async () => { release(ANSWER) })

    await waitFor(() => expect(screen.getByRole('button', { name: 'Enviar' })).toBeEnabled())
  })
})
