import type { components } from '@alinha/api-client'
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { AskConsultant, LegalAssistant, type AssistantAnswer } from './Assistant'
import { ToastProvider } from './Toast'

const SOURCE = 'Decreto-Lei n.º 125/2025, artigo 27.º'
const OTHER_SOURCE = 'Regulamento 756/2026, anexo I'

const ANSWER: AssistantAnswer = {
  text: `Adote medidas técnicas e organizativas [${SOURCE}].`,
  sources: [SOURCE, OTHER_SOURCE],
  notAnswered: false,
  aiGenerated: true,
  generatedAt: '2026-12-02T10:00:00Z',
  consultantEmail: null,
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

  it('offers the consultant action when the answer is not answered', async () => {
    ask(async () => ({
      ...ANSWER,
      text: 'Não tenho essa informação na legislação de referência da plataforma. Pergunte à equipa de consultoria.',
      sources: [],
      notAnswered: true,
      consultantEmail: 'consultor@exemplo.pt',
    }))

    const link = await screen.findByRole('link', { name: 'Falar com a equipa de consultoria' })
    expect(link).toHaveAttribute('href', expect.stringMatching(/^mailto:consultor@exemplo\.pt\?/))
    expect(link.getAttribute('href')).toContain(encodeURIComponent('Que medidas técnicas tenho de tomar?'))
    expect(screen.queryByRole('list', { name: 'Fontes da resposta' })).not.toBeInTheDocument()
  })

  it('also offers the consultant action after a cited answer', async () => {
    ask(async () => ({ ...ANSWER, consultantEmail: 'consultor@exemplo.pt' }))

    const link = await screen.findByRole('link', { name: 'Falar com a equipa de consultoria' })
    expect(link).toHaveAttribute('href', expect.stringMatching(/^mailto:consultor@exemplo\.pt\?/))
  })

  it('copies the question when there is no consultant address', async () => {
    const writeText = vi.fn(async () => {})
    Object.defineProperty(navigator, 'clipboard', { value: { writeText }, configurable: true })
    ask(async () => ANSWER)

    fireEvent.click(await screen.findByRole('button', { name: 'Falar com a equipa de consultoria' }))

    expect(writeText).toHaveBeenCalledWith('Que medidas técnicas tenho de tomar?')
    expect(await screen.findByText('Pergunta copiada. Envie-a à equipa de consultoria.')).toBeInTheDocument()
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

  it('the consultant action uses the question that was answered, not what the box says afterwards', async () => {
    ask(async () => ({
      ...ANSWER,
      sources: [],
      notAnswered: true,
      consultantEmail: 'consultor@exemplo.pt',
    }), 'Qual é o prazo de notificação?')
    expect(await screen.findByRole('link', { name: 'Falar com a equipa de consultoria' })).toBeInTheDocument()

    fireEvent.change(screen.getByLabelText('A sua pergunta'), { target: { value: 'Outra coisa entretanto.' } })

    const href = screen.getByRole('link', { name: 'Falar com a equipa de consultoria' }).getAttribute('href')!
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

  it('keeps its answer type assignable to the contract’s', () => {
    // The panel keeps its own type (the design system imports nothing at runtime); this compile-time check fails when
    // the contract moves, e.g. `consultantEmail` stops being required and nullable.
    const fromContract: components['schemas']['AssistantAnswer'] = ANSWER
    const fromPanel: AssistantAnswer = fromContract
    expect(fromPanel).toBe(ANSWER)
  })
})

describe('AskConsultant as a line of text', () => {
  it.each([
    ['a link, with an address', 'ana@consultora.pt', 'link'],
    ['a button that copies the question, without one', null, 'button'],
  ] as const)('is %s that looks like a link', (_, email, role) => {
    render(<ToastProvider><AskConsultant email={email} question="Olá" variant="link" /></ToastProvider>)
    expect(screen.getByRole(role, { name: 'Falar com a equipa de consultoria' })).toHaveClass('text-brand', 'hover:underline')
  })
})
