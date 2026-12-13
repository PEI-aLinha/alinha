import { fireEvent, render, screen } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { AIBadge, Badge, CriticalityBadge, RiskBadge, levelClass } from './Badge'
import { Card, Note, StatCard } from './Card'
import { PageHeader } from './PageHeader'
import { PaneModeContext } from './PaneMode'
import { ErrorDescriberProvider, type ErrorDescription } from './ErrorDescriber'
import { EmptyState, ErrorState, SkeletonRows } from './States'

describe('badges', () => {
  it('say the level in words, not only in colour', () => {
    render(<><RiskBadge level="high" prefix="Risco " /><CriticalityBadge level="medium" /><CriticalityBadge level="high" /><CriticalityBadge level="low" /><Badge tone="outline">Rascunho</Badge></>)
    expect(screen.getByText(/Risco\s+Alto/)).toBeInTheDocument()
    expect(screen.getByText('Média')).toBeInTheDocument()
    expect(screen.getByText('Alta')).toHaveClass('bg-brand-deep')
    expect(screen.getByText('Baixa')).toHaveClass('bg-paper-deep')
    expect(screen.getByText('Rascunho')).toBeInTheDocument()
    expect(levelClass('low')).toBe('bg-risk-low text-risk-low-ink')
  })

  it('label AI content as a proposal, as information or as generated', () => {
    render(<><AIBadge /><AIBadge kind="info" onDark /><AIBadge kind="generated" /></>)
    expect(screen.getByText('Proposta pela IA · por validar')).toBeInTheDocument()
    expect(screen.getByText('Gerado por IA · apenas informativo')).toBeInTheDocument()
    expect(screen.getByText('Gerado por IA')).toBeInTheDocument()
  })
})

describe('cards', () => {
  it('a stat card with onClick has one button named by its label and value', () => {
    const onClick = vi.fn()
    render(<StatCard label="Ativos" value={12} caption="3 críticos" onClick={onClick}>pré-visualização</StatCard>)
    fireEvent.click(screen.getByRole('button', { name: 'Ativos 12' }))
    expect(onClick).toHaveBeenCalledOnce()
  })

  it('a clickable stat card keeps its heading and puts no block content inside the button', () => {
    render(<StatCard label="Riscos" value={4} caption="2 altos" labelAs="h3" onClick={() => {}} />)
    expect(screen.getByRole('heading', { level: 3, name: 'Riscos' })).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Riscos 4' })).toBeEmptyDOMElement()
  })

  it('a stat card without onClick is not interactive', () => {
    render(<><StatCard label="Riscos" value={4} labelAs="h3" /><Card soft>x</Card><Note>Guardado automaticamente</Note></>)
    expect(screen.queryByRole('button')).not.toBeInTheDocument()
    expect(screen.getByRole('heading', { level: 3, name: 'Riscos' })).toBeInTheDocument()
    expect(screen.getByRole('note')).toHaveTextContent('Guardado automaticamente')
  })
})

describe('PageHeader', () => {
  it('is the page h1, with optional subtitle, help and actions', () => {
    render(<PageHeader title="Ativos" subtitle="O que a empresa usa" actions={<button>Novo ativo</button>} help={<button>Ajuda</button>} />)
    expect(screen.getByRole('heading', { level: 1, name: 'Ativos' })).toBeInTheDocument()
    expect(screen.getByText('O que a empresa usa')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Novo ativo' })).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Ajuda' })).toBeInTheDocument()
  })

  it('works with just a title', () => {
    render(<PageHeader title="Painel" />)
    expect(screen.getByRole('heading', { level: 1, name: 'Painel' })).toBeInTheDocument()
  })
})

describe('states', () => {
  it('the empty state takes the heading level it is given', () => {
    render(<EmptyState title="Ainda não há ativos" headingLevel={2} action={<button>Adicionar</button>}>Comece por adicionar um.</EmptyState>)
    expect(screen.getByRole('heading', { level: 2, name: 'Ainda não há ativos' })).toBeInTheDocument()
  })

  it('the error state without a describer says only that it could not load, and offers a retry', () => {
    const onRetry = vi.fn()
    render(<ErrorState error={new Error('HTTP 503')} onRetry={onRetry} />)
    expect(screen.getByRole('heading', { name: 'Não conseguimos carregar estes dados' })).toBeInTheDocument()
    expect(screen.getByRole('alert')).toHaveTextContent('Tente de novo dentro de instantes.')
    expect(screen.queryByText(/HTTP 503/)).not.toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: 'Tentar de novo' }))
    expect(onRetry).toHaveBeenCalledOnce()
  })

  const described = (description: ErrorDescription, onRetry?: () => void) =>
    render(
      <ErrorDescriberProvider describe={() => description}>
        <ErrorState error={new Error('x')} onRetry={onRetry} />
      </ErrorDescriberProvider>,
    )

  it('shows what the describer says, with the technical detail folded', () => {
    described({ title: 'Título', message: 'Mensagem.', canRetry: true, technicalDetail: 'x is undefined' })
    expect(screen.getByRole('heading', { name: 'Título' })).toBeInTheDocument()
    expect(screen.getByRole('alert')).toHaveTextContent('Mensagem.')
    expect(screen.getByText('x is undefined')).toBeInTheDocument()
    expect(screen.queryByRole('button')).not.toBeInTheDocument()
  })

  it('offers no retry when asking again cannot work, only the describer\'s action', () => {
    const run = vi.fn()
    described({ title: 'Título', message: 'Mensagem.', canRetry: false, action: { label: 'Atualizar a página', run } }, () => {})
    expect(screen.queryByRole('button', { name: 'Tentar de novo' })).not.toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: 'Atualizar a página' }))
    expect(run).toHaveBeenCalledOnce()
  })

  it('loading rows are announced once, as a status', () => {
    render(<SkeletonRows rows={2} />)
    expect(screen.getByRole('status', { name: 'A carregar…' })).toBeInTheDocument()
  })
})

describe('PageHeader in the side pane', () => {
  it('shows nothing: no title, subtitle, help or actions', () => {
    const { container } = render(
      <PaneModeContext.Provider value>
        <PageHeader title="Ativos" subtitle="O que a empresa usa" actions={<button>Exportar registo</button>} help={<button>Ajuda</button>} />
      </PaneModeContext.Provider>,
    )
    expect(container).toBeEmptyDOMElement()
  })
})
