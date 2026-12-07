import { render, screen } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import { Section, twoColumns } from './Section'

describe('Section', () => {
  it('is a group named by its title', () => {
    render(<Section title="Dados da empresa"><input aria-label="Nome" /></Section>)
    expect(screen.getByRole('group', { name: 'Dados da empresa' })).toContainElement(screen.getByRole('textbox', { name: 'Nome' }))
  })

  it('describes the group with its description', () => {
    render(<Section title="Contacto" description="Só usamos estes dados para o contactar."><input aria-label="Email" /></Section>)
    expect(screen.getByRole('group', { name: 'Contacto' })).toHaveAccessibleDescription('Só usamos estes dados para o contactar.')
  })

  it('has no description when none is given', () => {
    render(<Section title="Contacto"><input aria-label="Email" /></Section>)
    expect(screen.getByRole('group', { name: 'Contacto' })).not.toHaveAttribute('aria-describedby')
  })

  it('lays two columns out from md, like the other option groups (alinha#214)', () => {
    expect(twoColumns).toContain('md:grid-cols-2')
    expect(twoColumns).not.toContain('sm:grid-cols-2')
  })
})
