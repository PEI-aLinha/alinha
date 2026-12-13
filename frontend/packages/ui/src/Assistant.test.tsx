import type { components } from '@alinha/api-client'
import { render, screen, within } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import { AnswerSources, type AssistantAnswer } from './Assistant'

const SOURCE = 'Decreto-Lei n.º 125/2025, artigo 27.º'

const ANSWER: AssistantAnswer = {
  text: `Adote medidas técnicas e organizativas [${SOURCE}].`,
  sources: [SOURCE],
  notAnswered: false,
  aiGenerated: true,
  generatedAt: '2026-12-02T10:00:00Z',
}

describe('AnswerSources', () => {
  it('lists the legislation and, apart, the organization data an answer used', () => {
    render(<AnswerSources sources={ANSWER.sources} organizationSources={[{ id: 'scope', label: 'Âmbito' }]} />)

    const list = screen.getByRole('list', { name: 'Fontes da resposta' })
    expect(within(list).getByText(SOURCE)).toBeInTheDocument()
    expect(within(list).getByText('Dados da organização:')).toBeInTheDocument()
  })

  it('renders nothing when the answer cites no source', () => {
    render(<AnswerSources sources={[]} />)

    expect(screen.queryByRole('list', { name: 'Fontes da resposta' })).not.toBeInTheDocument()
  })

  it('keeps its answer type assignable to the contract’s', () => {
    // The design system keeps its own type (it imports nothing at runtime); this compile-time check fails when
    // the contract moves.
    const fromContract: components['schemas']['AssistantAnswer'] = ANSWER
    const fromPanel: AssistantAnswer = fromContract
    expect(fromPanel).toBe(ANSWER)
  })
})
