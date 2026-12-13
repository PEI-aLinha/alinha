import { describe, expect, it } from 'vitest'
import { fireEvent, screen, waitFor, within } from '@testing-library/react'
import { Link, Route, Routes } from 'react-router'
import type { FrontendPlugin } from '@alinha/plugin-sdk'
import { AssistantPage } from './AssistantPage'
import { PageHeader, usePaneCompact } from '@alinha/ui'
import { validPaneRoute } from './pane'
import { fakeApi, renderWithHost } from './test/renderWithHost'

const plugin = (id: string, routes: FrontendPlugin['routes']): FrontendPlugin => ({ id, name: id, routes, nav: [] }) as FrontendPlugin

function Compact() { return <p>{usePaneCompact() ? 'compacto' : 'largo'}</p> }

const PLUGINS = [plugin('assets', {
  client: [
    { path: 'compact', handle: { title: 'Compacto' }, element: <Compact /> },
    { path: 'assets', handle: { title: 'Ativos' }, element: <section><p>Lista de ativos</p><Link to="../risks">Ver os riscos</Link></section> },
    { path: 'risks', handle: { title: 'Riscos' }, element: <p>Registo de riscos</p> },
    { path: 'log', handle: { title: 'Registo' }, element: <section><PageHeader title="Registo de atividade" subtitle="Tudo o que aconteceu" actions={<button>Exportar registo</button>} /><p>Entradas do registo</p></section> },
  ],
})]

function renderAt(url: string) {
  const api = fakeApi({ 'GET /assistant/conversations': { conversations: [] } })
  return renderWithHost(
    <Routes><Route path="/org/:org/assistant/:conversationId?" element={<AssistantPage plugins={PLUGINS} />} /></Routes>,
    { url, host: { api } },
  )
}

describe('a page beside the chat', () => {
  it('shows only the content: no page title, subtitle or header actions, and the pane keeps its name', async () => {
    renderAt('/org/acme/assistant?ver=log')

    const pane = await screen.findByRole('complementary', { name: 'Ao lado do chat: Registo' })
    expect(within(pane).getByText('Entradas do registo')).toBeTruthy()
    expect(within(pane).queryByText('Registo de atividade')).toBeNull()
    expect(within(pane).queryByText('Tudo o que aconteceu')).toBeNull()
    expect(within(pane).queryByRole('button', { name: 'Exportar registo' })).toBeNull()
    expect(pane.querySelector('[data-pane]')).not.toBeNull()
  })

  it('gives the page the compact variants (the panel width is not measurable in jsdom, so it counts as narrow)', async () => {
    renderAt('/org/acme/assistant?ver=compact')

    const pane = await screen.findByRole('complementary', { name: 'Ao lado do chat: Compacto' })
    expect(within(pane).getByText('compacto')).toBeTruthy()
  })

  it('opens the page the address names next to the conversation, with its title', async () => {
    renderAt('/org/acme/assistant?ver=assets')

    const pane = await screen.findByRole('complementary', { name: 'Ao lado do chat: Ativos' })
    expect(within(pane).getByText('Lista de ativos')).toBeTruthy()
    expect(within(pane).getByRole('link', { name: 'Abrir em página inteira' }).getAttribute('href')).toBe('/org/acme/assets')
    expect(screen.getByRole('button', { name: 'Nova conversa' })).toBeTruthy()
  })

  it('shows no panel without a page, or with an address that is not a page of the area', async () => {
    renderAt('/org/acme/assistant?ver=..%2F..%2Fadmin')

    await screen.findByRole('button', { name: 'Nova conversa' })
    expect(screen.queryByRole('complementary')).toBeNull()
  })

  it('keeps a link inside the panel in the panel: the window stays on the chat', async () => {
    const { router } = renderAt('/org/acme/assistant?ver=assets')
    const pane = await screen.findByRole('complementary', { name: /Ativos/ })

    fireEvent.click(within(pane).getByRole('link', { name: 'Ver os riscos' }))

    expect(await screen.findByRole('complementary', { name: 'Ao lado do chat: Riscos' })).toBeTruthy()
    expect(screen.getByText('Registo de riscos')).toBeTruthy()
    expect(router.state.location.pathname).toBe('/org/acme/assistant')
    expect(router.state.location.search).toBe('?ver=risks')
  })

  it('closes with the button and the chat takes the whole width again', async () => {
    const { router } = renderAt('/org/acme/assistant?ver=assets')
    await screen.findByRole('complementary')

    fireEvent.click(screen.getByRole('button', { name: 'Fechar o painel' }))

    await waitFor(() => expect(screen.queryByRole('complementary')).toBeNull())
    expect(router.state.location.search).toBe('')
  })

  it('says so, inside the panel, when the area has no such page', async () => {
    renderAt('/org/acme/assistant?ver=nao-existe')

    const pane = await screen.findByRole('complementary')
    expect(within(pane).getByText(/não está disponível ao lado do chat/)).toBeTruthy()
  })
})

describe('validPaneRoute', () => {
  it.each([['assets', 'assets'], ['assessment/abc-123', 'assessment/abc-123'], ['', null], [null, null], ['/assets', null], ['../x', null], ['assets?x=1', null], ['https://evil.test', null], ['Assets', null]])(
    '%j -> %j', (input, expected) => expect(validPaneRoute(input)).toBe(expected),
  )
})
