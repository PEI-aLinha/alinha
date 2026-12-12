import { afterEach, describe, expect, it, vi } from 'vitest'
import { act, fireEvent, screen, waitFor } from '@testing-library/react'
import type { FrontendPlugin } from '@alinha/plugin-sdk'
import { json, meFor, renderApp } from '../test-utils'

/** A consultant switching client must not take anything of the previous one along: drafts, pending sends, failures. */

afterEach(() => vi.unstubAllGlobals())

const BASE = '/api/assistant/conversations'
const NOW = '2026-12-01T10:00:00Z'
const conversation = (id: string) => ({
  id, kind: 'question', topic: 'Do cliente A', status: 'open', mine: true, createdAt: NOW, updatedAt: NOW, messages: [],
})

function Tasks() {
  return <h1>Tarefas</h1>
}
const tasksPlugin: FrontendPlugin = {
  id: 'tasks', name: 'Tasks', routes: { consultant: [{ path: 'tasks', Component: Tasks }] }, nav: [],
}

function render(url: string) {
  // The first client's question hangs until the test answers it.
  let create: (response: Response) => void = () => {}
  const view = renderApp({
    url,
    plugins: [tasksPlugin],
    me: meFor('consultant', { permissions: ['plugins:read', 'session:read', 'conversation:read', 'conversation:write'] }),
    api: async (path, init) => {
      const method = init.method ?? 'GET'
      if (path === BASE && method === 'GET') return json({ consultantEmail: null, conversations: [] })
      if (path === BASE && method === 'POST') return new Promise<Response>((resolve) => { create = resolve })
      return json({}, 404)
    },
  })
  return { ...view, answerCreate: () => act(async () => { create(json(conversation('a1'), 201)) }) }
}

const composer = () => screen.findByRole('textbox', { name: 'A sua pergunta' })
const type = async (value: string) => fireEvent.change(await composer(), { target: { value } })
const send = () => fireEvent.click(screen.getByRole('button', { name: 'Enviar mensagem' }))
const typing = () => screen.queryByRole('status', { name: 'O assistente está a escrever' })

describe('switching client', () => {
  it('on the page: an unsent draft stays behind', async () => {
    const { router } = render('/portfolio/acme/assistant')
    await type('Rascunho do cliente A')

    await act(() => router.navigate('/portfolio/beta/assistant'))

    expect(await composer()).toHaveValue('')
  })

  it('on the page: a send in flight neither shows nor moves the next client to its conversation', async () => {
    const { router, answerCreate } = render('/portfolio/acme/assistant')
    await type('Pergunta do cliente A')
    send()
    await waitFor(() => expect(typing()).toBeInTheDocument())

    await act(() => router.navigate('/portfolio/beta/assistant'))
    await composer()
    expect(typing()).not.toBeInTheDocument()
    await answerCreate()

    expect(router.state.location.pathname).toBe('/portfolio/beta/assistant')
    expect(screen.queryByText('Pergunta do cliente A')).not.toBeInTheDocument()
    expect(screen.queryAllByRole('alert').map((a) => a.textContent).join('')).toBe('')
    expect(await composer()).toHaveValue('')
  })

  it('in the floating panel: closes, and reopens without the draft', async () => {
    const { router } = render('/portfolio/acme/tasks')
    await screen.findByRole('heading', { name: 'Tarefas' })
    const open = () => fireEvent.click(screen.getAllByRole('button', { name: 'Assistente IA' })[0])
    open()
    await type('Rascunho do cliente A')

    await act(() => router.navigate('/portfolio/beta/tasks'))

    await screen.findByRole('heading', { name: 'Tarefas' })
    expect(screen.queryByRole('dialog', { name: 'Assistente da aLinha' })).not.toBeInTheDocument()
    open()
    expect(await composer()).toHaveValue('')
  })
})
