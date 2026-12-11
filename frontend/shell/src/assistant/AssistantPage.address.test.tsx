import { describe, expect, it } from 'vitest'
import { fireEvent, screen, waitFor } from '@testing-library/react'
import { Route, Routes } from 'react-router'
import { AssistantPage } from './AssistantPage'
import { fakeApi, renderWithHost } from './test/renderWithHost'

describe('AssistantPage addresses', () => {
  it('takes the organization from the address, also before the host knows it', async () => {
    const api = fakeApi({ 'GET /assistant/conversations': { consultantEmail: null, conversations: [] } })
    const { router } = renderWithHost(
      <Routes><Route path="/org/:org/assistant/:conversationId?" element={<AssistantPage />} /></Routes>,
      { url: '/org/acme/assistant/gone', host: { api, organization: null } },
    )

    // An unknown conversation sends the person back to the new one.
    await waitFor(() => expect(router.state.location.pathname).toBe('/org/acme/assistant'))
    fireEvent.click(screen.getByRole('button', { name: 'Nova conversa' }))
    expect(router.state.location.pathname).toBe('/org/acme/assistant')
  })
})
