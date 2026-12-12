import { useParams } from 'react-router'
import { ASSISTANT_PATH } from '../../routing/plugins'
import { ChatPage } from '../ChatPage'
import { usePortfolioChat } from './usePortfolioChat'

/** Where a portfolio conversation lives; `assistant` is reserved at /portfolio so it is never a client's slug. */
const BASE = `/portfolio/${ASSISTANT_PATH}`

/**
 * «Assistente» for the consultant across ALL their clients (`/portfolio/assistant`, ADR 0028): the same page as a
 * client's (no hand off); the assistant proposes actions for one client and the consultant confirms (ADR 0030).
 */
export function PortfolioAssistantPage() {
  const { conversationId } = useParams()
  return <ChatPage base={BASE} current={conversationId ?? null} useChat={usePortfolioChat} />
}
