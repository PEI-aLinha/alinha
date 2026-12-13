import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it, vi } from 'vitest'
import { screen } from '@testing-library/react'
import { ChatThread, type ChatThreadProps } from './ChatThread'
import { Progress } from './Progress'
import { renderWithHost } from './test/renderWithHost'
import { render } from '@testing-library/react'

const base: ChatThreadProps = {
  layout: 'page', onHandoff: vi.fn(), canReview: false, suggestions: [], greeting: 'g', draft: '', onDraftChange: vi.fn(),
  onSend: vi.fn(), onPolicyDraft: vi.fn(), onStartPolicy: vi.fn(), onApprove: vi.fn(), startingPolicy: false,
  onReply: vi.fn(), onHandback: vi.fn(), pendingText: null, failure: null,
}

const css = readFileSync(resolve(process.cwd(), '../packages/ui/src/theme.css'), 'utf8')

describe('assistant visual effects', () => {
  it('keeps the aurora and the composer halo calm while idle', () => {
    renderWithHost(<ChatThread {...base} />)
    expect(screen.getByTestId('aurora')).toHaveAttribute('data-busy', 'false')
    expect(screen.getByTestId('aurora').querySelectorAll('b')).toHaveLength(5)
    expect(screen.getByRole('form', { name: 'Escrever ao assistente' })).toHaveAttribute('data-busy', 'false')
  })

  it('intensifies both while a question is in flight, and once a stage is set', () => {
    const first = renderWithHost(<ChatThread {...base} pendingText="Olá" />)
    expect(screen.getByTestId('aurora')).toHaveAttribute('data-busy', 'true')
    expect(screen.getByRole('form', { name: 'Escrever ao assistente' })).toHaveAttribute('data-busy', 'true')
    first.unmount()
    renderWithHost(<ChatThread {...base} stage="drafting" />)
    expect(screen.getByTestId('aurora')).toHaveAttribute('data-busy', 'true')
  })

  it('hides the decoration from assistive technology and has one polite live status in the progress', () => {
    render(<Progress stage="drafting" done={['a']} />)
    expect(screen.getByTestId('ai-orb')).toHaveAttribute('aria-hidden', 'true')
    expect(document.querySelectorAll('[aria-live="polite"]')).toHaveLength(1)
  })

  it('switches every motion off with reduced motion and forced colours, leaving a still accent', () => {
    const reduced = css.slice(css.lastIndexOf('@media (prefers-reduced-motion: reduce)'))
    for (const rule of ['.aurora > i', '.composer-glow', '.shimmer-text', '.tick-pop', '.ai-orb::before', '.reveal-in']) expect(reduced).toContain(rule)
    expect(reduced).toMatch(/\.aurora\[data-busy='true'\] \{ opacity/)
    expect(reduced).toContain(".aurora[data-busy='true'] > b { opacity: 0.45 }")
    const forced = css.slice(css.lastIndexOf('@media (forced-colors: active)'))
    expect(forced).toContain('.aurora { display: none }')
  })

  it('fades the vivid busy layers in over 0.8s, only with GPU-friendly properties', () => {
    expect(css).toMatch(/\.aurora > b \{[^}]*opacity: 0;[^}]*transition: opacity 0\.8s/)
    expect(css).toContain(".aurora[data-busy='true'] > b { opacity: var(--aurora-vivid, 0.85) }")
    for (const kf of ['aurora-spin', 'aurora-roam-a', 'aurora-roam-b']) {
      const body = css.slice(css.indexOf(`@keyframes ${kf}`), css.indexOf(`@keyframes ${kf}`) + 300)
      expect(body).toContain('transform')
      expect(body).not.toMatch(/\b(left|top|width|height|margin)\s*:/)
    }
  })

  it('defines the tuning properties and no hard-coded colour outside the token blocks', () => {
    for (const knob of ['--aurora-calm', '--aurora-busy', '--aurora-slow', '--aurora-fast', '--halo-ms', '--halo-glow']) expect(css).toContain(knob)
    const effects = css.slice(css.lastIndexOf('/*\n   * The assistant is working'))
    expect(effects).not.toMatch(/#[0-9a-fA-F]{3,8}\b/)
  })
})
