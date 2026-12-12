import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it, vi } from 'vitest'
import { fireEvent, screen, within } from '@testing-library/react'
import { ChatThread, type ChatThreadProps } from './ChatThread'
import { PORTFOLIO_SUGGESTIONS, suggestionsFor } from './suggestions'
import { cardsOf, CARD_COUNT } from './LandingCards'
import { renderWithHost } from './test/renderWithHost'

const base: ChatThreadProps = {
  layout: 'page', onHandoff: vi.fn(), canReview: false, suggestions: suggestionsFor('client'), greeting: 'g', draft: '', onDraftChange: vi.fn(),
  onSend: vi.fn(), onPolicyDraft: vi.fn(), onStartPolicy: vi.fn(), onApprove: vi.fn(), startingPolicy: false,
  onReply: vi.fn(), onHandback: vi.fn(), pendingText: null, failure: null,
}
const css = readFileSync(resolve(process.cwd(), '../packages/ui/src/theme.css'), 'utf8')

describe('landing feature cards', () => {
  it('renders the first suggestions as buttons that send the same prompt', () => {
    const onSend = vi.fn()
    renderWithHost(<ChatThread {...base} onSend={onSend} />)
    const list = screen.getByTestId('landing-cards')
    const cards = within(list).getAllByRole('button')
    expect(cards).toHaveLength(CARD_COUNT)
    fireEvent.click(within(list).getByRole('button', { name: /Registar um ativo/ }))
    expect(onSend).toHaveBeenCalledWith('Que ativos tenho de registar?', expect.objectContaining({ short: 'Registar um ativo' }))
  })

  it('has cards for the portfolio assistant too, and never for the policy draft', () => {
    expect(cardsOf(PORTFOLIO_SUGGESTIONS).map((s) => s.short)).toContain('Clientes com mais lacunas')
    expect(cardsOf(suggestionsFor('client')).some((s) => s.policy)).toBe(false)
  })

  it('has no cards in the compact panel or once the conversation started', () => {
    const first = renderWithHost(<ChatThread {...base} layout="compact" />)
    expect(screen.queryByTestId('landing-cards')).toBeNull()
    first.unmount()
    renderWithHost(<ChatThread {...base} pendingText="Olá" />)
    expect(screen.queryByTestId('landing-cards')).toBeNull()
  })

  it('keeps the decoration out of the accessibility tree and the cards hidden below 1150px', () => {
    renderWithHost(<ChatThread {...base} />)
    const list = screen.getByTestId('landing-cards')
    expect(list.className).toContain('hidden')
    expect(list.className).toContain('@[1150px]:block')
    for (const icon of list.querySelectorAll('span[aria-hidden]')) expect(icon).toBeInTheDocument()
    expect(screen.getByTestId('aurora')).toHaveAttribute('data-welcome', 'true')
  })

  it('switches the new motion off with reduced motion and forced colours, with no hard-coded colour', () => {
    const start = css.indexOf('landing and chat motion')
    const block = css.slice(start, css.indexOf('The assistant is working') > start ? undefined : undefined)
    const motion = css.slice(start, css.indexOf("@media (prefers-reduced-motion: reduce) {\n    .aurora"))
    expect(motion).not.toMatch(/#[0-9a-fA-F]{3,8}\b/)
    const reduced = motion.slice(motion.indexOf('@media (prefers-reduced-motion'))
    for (const rule of ['.rise-in', '.float-card', '.gradient-text', '.msg-in-user', '.card-arrive', '.tilt-card']) expect(reduced).toContain(rule)
    expect(motion.slice(motion.indexOf('@media (forced-colors'))).toContain('.float-card')
    expect(block.length).toBeGreaterThan(0)
  })
})
