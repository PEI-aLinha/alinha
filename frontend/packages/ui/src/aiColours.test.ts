// @vitest-environment node
import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'

const theme = readFileSync(new URL('./theme.css', import.meta.url), 'utf8')
const inlineAi = readFileSync(new URL('./inline-ai.css', import.meta.url), 'utf8')

const TOKENS: Record<string, string> = {
  paper: '#ffffff', 'brand-deep': '#063632', 'aurora-mint': '#6fd6bf', 'aurora-teal': '#2fa89a',
  'ia-teal': '#2fa89a', 'ia-sky': '#8fb8f2', 'ia-violet': '#b7a4f0',
}
const rgb = (hex: string) => [1, 3, 5].map((i) => parseInt(hex.slice(i, i + 2), 16))
const lum = (c: number[]) => {
  const [r, g, b] = c.map((v) => v / 255).map((v) => (v <= 0.03928 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4))
  return 0.2126 * r + 0.7152 * g + 0.0722 * b
}
const ratio = (a: number[], b: number[]) => { const [x, y] = [lum(a), lum(b)].sort((m, n) => n - m); return (x + 0.05) / (y + 0.05) }
/** `color-mix(in srgb, <token> P%, brand-deep)` as the browser computes it. */
const mixOverDeep = (token: string, pct: number) => rgb(TOKENS[token]!).map((v, i) => v * (pct / 100) + rgb(TOKENS['brand-deep']!)[i]! * (1 - pct / 100))

describe('AI colours in light mode', () => {
  it('has a light-only block for the shimmer text, the orb and the halo, leaving dark as it was', () => {
    for (const sel of ['.shimmer-text', '.ai-orb::before', '.ai-orb::after', '.composer-glow', '.aurora > i:nth-child(1)']) {
      expect(theme).toContain(`:root:not([data-theme='dark']) ${sel}`)
    }
  })

  it('keeps every light shimmer stop at 4.5:1 or more over the paper', () => {
    const light = theme.slice(theme.indexOf(":root:not([data-theme='dark']) .shimmer-text"))
    const stops = [...light.slice(0, light.indexOf('}')).matchAll(/var\(--color-(aurora-\w+)\) (\d+)%, var\(--color-brand-deep\)/g)]
    expect(stops.length).toBeGreaterThan(0)
    for (const [, token, pct] of stops) expect(ratio(mixOverDeep(token!, Number(pct)), rgb(TOKENS.paper!))).toBeGreaterThanOrEqual(4.5)
  })

  it('keeps the inline shimmer stops at 4.5:1 and tints the thinking card with real colour, not soft-light', () => {
    const block = inlineAi.slice(inlineAi.indexOf(":root:not([data-theme='dark']) .inline-ai-busy .shimmer-text"))
    const stops = [...block.slice(0, block.indexOf('}')).matchAll(/var\(--(ia-\w+)\) (\d+)%, var\(--color-brand-deep\)/g)]
    for (const [, token, pct] of stops) expect(ratio(mixOverDeep(token!, Number(pct)), rgb(TOKENS.paper!))).toBeGreaterThanOrEqual(4.5)
    const thinking = inlineAi.slice(inlineAi.indexOf(":root:not([data-theme='dark']) .inline-ai-thinking"))
    const rule = thinking.slice(0, thinking.indexOf('\n}'))
    expect(rule).toContain('background-blend-mode: normal')
    expect(rule).toContain('--ia-tint: 40%')
  })

  it('keeps the reduced-motion and forced-colors rules', () => {
    expect(inlineAi).toContain('prefers-reduced-motion')
    expect(inlineAi).toContain("forced-colors: active) {\n  .inline-ai-panel")
    expect(theme).toContain('.shimmer-text { background-image: none')
  })

  it('gives the busy aurora saturated blue, violet, pink and peach tokens in both themes', () => {
    for (const name of ['blue', 'violet', 'pink', 'peach']) {
      expect([...theme.matchAll(new RegExp(`--color-aurora-${name}: #[0-9a-f]{6};`, 'g'))]).toHaveLength(2)
    }
  })
})
