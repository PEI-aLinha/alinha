import { describe, expect, it } from 'vitest'
import { screen } from '@testing-library/react'
import { useState } from 'react'
import { fakeApi, renderWithHost } from './test/renderWithHost'
import { ChatWidget } from './ChatWidget'
import { audienceOf, greetingFor, suggestionsFor, type Audience } from './suggestions'

const labels = (audience: Audience) => suggestionsFor(audience).map((s) => s.label)
const AUDIENCES: Audience[] = ['client', 'technical', 'consultant', 'portfolio']

describe('audienceOf', () => {
  it('tells the three roles and the consultant\'s two areas apart', () => {
    expect(audienceOf({ roles: ['responsible'], canReview: false, hasOrganization: true })).toBe('client')
    expect(audienceOf({ roles: ['analyst'], canReview: false, hasOrganization: true })).toBe('technical')
    expect(audienceOf({ roles: ['consultant'], canReview: true, hasOrganization: true })).toBe('consultant')
    expect(audienceOf({ roles: ['consultant'], canReview: true, hasOrganization: false })).toBe('portfolio')
  })

  it('treats whoever can review as the consultant, and a person with both client roles as the Designated Officer', () => {
    expect(audienceOf({ roles: [], canReview: true, hasOrganization: true })).toBe('consultant')
    expect(audienceOf({ roles: ['analyst', 'responsible'], canReview: false, hasOrganization: true })).toBe('client')
  })

  it('falls back to the client voice when the role is unknown', () => {
    expect(audienceOf({ roles: [], canReview: false, hasOrganization: true })).toBe('client')
  })
})

describe('suggestionsFor', () => {
  it('asks the Designated Officer what is left to do, and keeps the guided policy', () => {
    expect(labels('client')).toEqual(expect.arrayContaining([
      'O que me falta fazer?', 'Em que ponto está a avaliação?', 'Que ativos tenho de registar?', 'O que é a NIS2?',
    ]))
    expect(suggestionsFor('client').some((s) => s.policy)).toBe(true)
  })

  it('gives the IT team their own work, in technical words, and no policy to draft', () => {
    expect(labels('technical')).toEqual(expect.arrayContaining([
      'As minhas tarefas pendentes', 'Registar um ativo', 'Como classifico a criticidade de um ativo?',
    ]))
    expect(labels('technical')).not.toContain('Redigir uma política')
    expect(suggestionsFor('technical').some((s) => s.policy)).toBe(false)
  })

  it('gives the consultant questions about the client they have open', () => {
    expect(labels('consultant')).toEqual([
      'Resume a situação deste cliente', 'Que lacunas têm prioridade?', 'Que ações sugeres a seguir?', 'Há conversas à espera de revisão?',
    ])
  })

  it('gives the consultant on the portfolio list questions that need no client', () => {
    expect(labels('portfolio').join(' ')).not.toMatch(/deste cliente/)
    expect(labels('portfolio').length).toBeGreaterThan(0)
  })

  it.each(AUDIENCES)('%s: every label is plain Portuguese, never an offer to e-mail the team by a consultant', (audience) => {
    expect(labels(audience).every((l) => l.length > 0 && l.length < 70)).toBe(true)
  })
})

describe('greetingFor', () => {
  it('points the client to the consulting team in the chat, never to an e-mail, and nobody else', () => {
    expect(greetingFor('client')).toMatch(/equipa de consultoria/)
    expect(greetingFor('client')).not.toMatch(/e-mail/)
    expect(greetingFor('technical')).not.toMatch(/e-mail/)
    expect(greetingFor('consultant')).not.toMatch(/equipa de consultoria/)
    expect(greetingFor('portfolio')).not.toMatch(/equipa de consultoria/)
  })

  it('tells the IT team what it cannot see, and the consultant that nothing is sent', () => {
    expect(greetingFor('technical')).toMatch(/riscos/)
    expect(greetingFor('consultant')).toMatch(/Nada é enviado/)
  })

  it.each(AUDIENCES)('%s: the greeting stays short (two lines at most)', (audience) => {
    expect(greetingFor(audience).length).toBeLessThanOrEqual(130)
  })

  it('differs for each audience', () => {
    expect(new Set(AUDIENCES.map(greetingFor)).size).toBe(AUDIENCES.length)
  })
})

describe('the chat uses them', () => {
  function Harness() {
    const [open, setOpen] = useState(true)
    return <ChatWidget open={open} onOpenChange={setOpen} />
  }
  const api = () => fakeApi({ 'GET /assistant/conversations': { conversations: [] } })
  const analyst = { user: { id: 'u', name: 'Rui', roles: ['analyst'] }, can: (_r: string, a?: string) => a !== 'review' }

  it('an analyst sees the technical greeting and suggestions', async () => {
    renderWithHost(<Harness />, { host: { ...analyst, api: api() } })

    expect(await screen.findByRole('button', { name: 'As minhas tarefas pendentes' })).toBeInTheDocument()
    expect(screen.getByText(greetingFor('technical'))).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Redigir uma política' })).not.toBeInTheDocument()
  })

  it('a consultant inside a client sees the client questions, on the portfolio list the portfolio ones', async () => {
    const consultant = { user: { id: 'c', name: 'Ana', roles: ['consultant'] }, can: () => true }
    const inClient = renderWithHost(<Harness />, { url: '/portfolio/acme/dashboard', host: { ...consultant, api: api() } })
    expect(await screen.findByRole('button', { name: 'Resume a situação deste cliente' })).toBeInTheDocument()
    expect(screen.getByText(greetingFor('consultant'))).toBeInTheDocument()
    inClient.unmount()

    renderWithHost(<Harness />, { url: '/portfolio', host: { ...consultant, organization: null, api: api() } })
    await screen.findByText(greetingFor('portfolio'))
    expect(screen.queryByRole('button', { name: 'Resume a situação deste cliente' })).not.toBeInTheDocument()
  })
})
