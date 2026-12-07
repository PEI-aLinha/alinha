import { afterEach, describe, expect, it, vi } from 'vitest'
import { fireEvent, screen } from '@testing-library/react'
import { Sparkles } from 'lucide-react'
import { useHost, type FrontendPlugin, type WidgetProps } from '@alinha/plugin-sdk'
import { json, meFor, renderApp } from '../test-utils'

afterEach(() => vi.unstubAllGlobals())

function Page() {
  return <h1>Página</h1>
}

/** A panel that says whether it is open and which organization's host it runs in. */
function Panel({ open, onOpenChange }: WidgetProps) {
  const { organization } = useHost()
  if (!open) return null
  return (
    <section aria-label="Painel do assistente">
      <p>Organização: {organization?.name ?? 'nenhuma'}</p>
      <button type="button" onClick={() => onOpenChange(false)}>Fechar painel</button>
    </section>
  )
}

const assistantPlugin: FrontendPlugin = {
  id: 'assistant',
  name: 'Assistente',
  routes: { client: [{ path: 'home', Component: Page }], consultant: [{ path: 'home', Component: Page }] },
  widgets: [{
    id: 'chat',
    areas: ['client', 'consultant'],
    resource: 'conversation',
    Component: Panel,
    launcher: { label: 'Assistente IA', icon: Sparkles },
  }],
}

function render(permissions: string[], url = '/org/acme/home', role: 'responsible' | 'consultant' = 'responsible') {
  return renderApp({
    url,
    plugins: [assistantPlugin],
    me: meFor(role, { permissions: ['plugins:read', 'session:read', 'portfolio:read', ...permissions] }),
    api: async () => json({ status: 'UP' }),
  })
}

describe('AppFrame plugin widgets', () => {
  it('opens the widget from its header button, inside the organization\'s host', async () => {
    render(['conversation:read'])
    await screen.findByRole('heading', { name: 'Página' })
    expect(screen.queryByRole('region', { name: 'Painel do assistente' })).not.toBeInTheDocument()

    // Desktop side bar and mobile top bar both carry the button.
    const buttons = screen.getAllByRole('button', { name: 'Assistente IA' })
    expect(buttons).toHaveLength(2)
    fireEvent.click(buttons[0])

    const panel = await screen.findByRole('region', { name: 'Painel do assistente' })
    expect(panel).toHaveTextContent('Organização: Acme, Lda.')
    expect(buttons[0]).toHaveAttribute('aria-expanded', 'true')

    fireEvent.click(screen.getByRole('button', { name: 'Fechar painel' }))
    expect(screen.queryByRole('region', { name: 'Painel do assistente' })).not.toBeInTheDocument()
    expect(buttons[0]).toHaveAttribute('aria-expanded', 'false')
  })

  it('shows neither button nor widget without the permission', async () => {
    render([])
    await screen.findByRole('heading', { name: 'Página' })

    expect(screen.queryByRole('button', { name: 'Assistente IA' })).not.toBeInTheDocument()
  })

  it('mounts the widget in the consultant\'s client area too', async () => {
    render(['conversation:read'], '/portfolio/acme/home', 'consultant')
    await screen.findByRole('heading', { name: 'Página' })

    expect(screen.getAllByRole('button', { name: 'Assistente IA' })).toHaveLength(2)
  })
})
