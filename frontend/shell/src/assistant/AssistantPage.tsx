import { useLocation, useParams } from 'react-router'
import type { FrontendPlugin } from '@alinha/plugin-sdk'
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
export function AssistantPage({ plugins }: { plugins: readonly FrontendPlugin[] }) {
  // Keyed by organization: drafts and a send in flight must not carry over to another client's page.
  const { org = '' } = useParams()
  return <AssistantPageBody key={org} plugins={plugins} />
}

function AssistantPageBody({ plugins }: { plugins: readonly FrontendPlugin[] }) {
  // The slug comes from the address: it is there even before the host knows the organization.
  const { org = '', conversationId } = useParams()
  const { pathname } = useLocation()
  const area = areaBase(pathname)
  const base = `${area}/${encodeURIComponent(org)}/${ASSISTANT_PATH}`
  // The page the assistant points to opens beside the chat, in this organization's own area.
  const pane = { plugins, area: area === '/portfolio' ? 'consultant' as const : 'client' as const, base: `${area}/${encodeURIComponent(org)}` }
  return <ChatPage base={base} current={conversationId ?? null} useChat={useOrganizationChat} pane={pane} />
}
