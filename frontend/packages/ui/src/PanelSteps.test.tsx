import { render, screen, within } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import { PanelSteps } from './PanelSteps'

describe('PanelSteps', () => {
  it('marks the steps done, current and to do, in words for screen readers', () => {
    render(<PanelSteps labels={['Conta', 'Segurança', 'Organização']} current={1} label="Passos do registo" />)

    const [account, security, organization] = within(screen.getByRole('list', { name: 'Passos do registo' })).getAllByRole('listitem')
    expect(account).toHaveTextContent('Conta (concluído)')
    expect(security).toHaveTextContent('Segurança (passo atual)')
    expect(security).toHaveAttribute('aria-current', 'step')
    expect(organization).toHaveTextContent('3Organização (por fazer)')
  })

  it('reads the status words a translated page gives', () => {
    render(<PanelSteps labels={['Account', 'Security']} current={0} label="Sign-up steps" status={{ done: 'done', current: 'current step', todo: 'to do' }} />)

    expect(screen.getByRole('list', { name: 'Sign-up steps' })).toHaveTextContent('Account (current step)')
  })
})
