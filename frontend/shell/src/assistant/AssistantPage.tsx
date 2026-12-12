import { useLocation, useParams } from 'react-router'
import { ASSISTANT_PATH } from '../routing/plugins'
import { areaBase } from './area'
import { ChatPage, type ChatPageProps } from './ChatPage'
import { useAssistantChat } from './useAssistantChat'

// No route: the assistant page itself says nothing about what the person is working on.
const useOrganizationChat: ChatPageProps['useChat'] = (input) => useAssistantChat({ enabled: true, ...input, route: undefined })

/**
 * «Assistente»: the assistant as a full page of one organization's area (ADR 0022). The address says which
 * conversation is open; without an id it is a new one.
 */
export function AssistantPage() {
  // Keyed by organization: drafts and a send in flight must not carry over to another client's page.
  const { org = '' } = useParams()
  return <AssistantPageBody key={org} />
}

function AssistantPageBody() {
  // The slug comes from the address: it is there even before the host knows the organization.
  const { org = '', conversationId } = useParams()
  const { pathname } = useLocation()
  const base = `${areaBase(pathname)}/${encodeURIComponent(org)}/${ASSISTANT_PATH}`
  return <ChatPage base={base} current={conversationId ?? null} useChat={useOrganizationChat} />
}
