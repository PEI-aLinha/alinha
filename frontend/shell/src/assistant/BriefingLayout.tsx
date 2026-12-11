import type { ReactNode } from 'react'
import { ClientBriefingPanel, useBriefingClient, useWideScreen } from './ClientBriefingPanel'

interface BriefingLayoutProps {
  /** The expanded (full screen) assistant: the briefing is a right column on wide screens, a strip otherwise. */
  expanded: boolean
  /** Puts a question in the composer; undefined when there is none to fill (reviewing a conversation). */
  onAsk?: (text: string) => void
  /** The chat thread. */
  children: ReactNode
}

/**
 * Puts the client briefing around the chat thread: a collapsible strip above it, or (expanded, wide) a column beside it.
 * For anyone who may not see the briefing, or outside a client, it is the thread and nothing else.
 */
export function BriefingLayout({ expanded, onAsk, children }: BriefingLayoutProps) {
  const visible = useBriefingClient() !== undefined
  const wide = useWideScreen()
  if (!visible) return <>{children}</>
  const column = expanded && wide
  return (
    <>
      <div className="flex min-h-0 min-w-0 flex-1 flex-col">
        {!column && <ClientBriefingPanel variant="strip" onAsk={onAsk} />}
        <div className="flex min-h-0 flex-1">{children}</div>
      </div>
      {column && <ClientBriefingPanel variant="column" onAsk={onAsk} />}
    </>
  )
}
