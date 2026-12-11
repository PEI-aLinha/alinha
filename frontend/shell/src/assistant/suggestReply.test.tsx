import { useState } from 'react'
import { describe, expect, it } from 'vitest'
import { fireEvent, screen, waitFor } from '@testing-library/react'
import { ApiError } from '@alinha/plugin-sdk'
import { fakeApi, renderWithHost } from './test/renderWithHost'
import { SuggestReply, suggestReplyPath } from './suggestReply'
import { ReviewPanel, HandoffPanel } from './ReviewPanel'
import type { Conversation } from './api'

const NOW = '2026-12-01T10:00:00Z'
const PATH = suggestReplyPath('c1')
const held: Conversation = {
  id: 'c1', kind: 'question', topic: 'T', status: 'awaiting_review', mine: false, createdAt: NOW, updatedAt: NOW,
  messages: [{ id: 'm1', role: 'assistant', text: 'Resposta retida', sources: [], organizationSources: [], aiGenerated: true, notAnswered: false, heldForReview: true, edited: false, createdAt: NOW }],
}

describe('SuggestReply', () => {
  it('fills the text with the draft, marks it as AI and sends nothing', async () => {
    const api = fakeApi({ [`POST ${PATH}`]: { text: 'Bom dia, segue a proposta.', aiGenerated: true } })
    function Host() {
      const [text, setText] = useState('')
      return <><SuggestReply conversationId="c1" onDraft={setText} /><output aria-label="texto">{text}</output></>
    }
    renderWithHost(<Host />, { host: { api } })

    fireEvent.click(screen.getByRole('button', { name: 'Sugerir resposta' }))

    await waitFor(() => expect(screen.getByLabelText('texto')).toHaveTextContent('Bom dia, segue a proposta.'))
    expect(screen.getByText(/Rascunho gerado por IA/)).toBeInTheDocument()
    expect(api).toHaveBeenCalledTimes(1)
    expect(api.mock.calls[0]![1]).toMatchObject({ method: 'POST' })
    expect(api.mock.calls[0]![1]?.body).toBeUndefined()
  })

  it('tells the person when the assistant is unavailable (503), and keeps the text', async () => {
    const api = fakeApi({ [`POST ${PATH}`]: new ApiError(503, PATH, undefined, { code: 'AI_UNAVAILABLE', detail: 'down' }) })
    renderWithHost(<SuggestReply conversationId="c1" onDraft={() => { throw new Error('must not fill') }} />, { host: { api } })

    fireEvent.click(screen.getByRole('button', { name: 'Sugerir resposta' }))

    expect(await screen.findByText(/O assistente não está disponível/)).toBeInTheDocument()
    expect(screen.queryByText(/Rascunho gerado por IA/)).not.toBeInTheDocument()
  })
})

describe('review flow', () => {
  it('ReviewPanel: the suggestion is added after what is already written and does not approve', async () => {
    const api = fakeApi({ [`POST ${PATH}`]: { text: 'Rascunho novo', aiGenerated: true } })
    renderWithHost(<ReviewPanel conversation={held} onApprove={() => Promise.reject(new Error('must not send'))} />, { host: { api } })

    fireEvent.click(screen.getByRole('button', { name: 'Sugerir resposta' }))

    await waitFor(() => expect(screen.getByLabelText('Resposta a enviar ao cliente')).toHaveValue('Resposta retida\n\nRascunho novo'))
    expect(api).toHaveBeenCalledTimes(1)
  })

  it('HandoffPanel: the suggestion fills the reply but does not send it', async () => {
    const api = fakeApi({ [`POST ${PATH}`]: { text: 'Olá, vamos ver isso.', aiGenerated: true } })
    renderWithHost(<HandoffPanel conversationId="c1" onReply={() => Promise.reject(new Error('must not send'))} onHandback={async () => undefined} />, { host: { api } })

    fireEvent.click(screen.getByRole('button', { name: 'Sugerir resposta' }))

    await waitFor(() => expect(screen.getByLabelText('Resposta ao cliente')).toHaveValue('Olá, vamos ver isso.'))
    expect(api).toHaveBeenCalledTimes(1)
  })
})
