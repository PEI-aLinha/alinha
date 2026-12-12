import type { ComponentType } from 'react'
import { matchPath } from 'react-router'
import type { HeaderBadge } from '@alinha/plugin-sdk'

export interface FrameLink {
  to: string
  label: string
  /** Shorter text for the mobile tab bar. */
  shortLabel?: string
  icon?: ComponentType<{ className?: string; strokeWidth?: number }>
  /** Active only on this exact path (e.g. the portfolio, which is the parent of every client page). */
  end?: boolean
  /** Position in the mobile tab bar (lower first); entries without one follow in menu order. */
  mobileOrder?: number
  /** Draws attention to this entry (the shell's own «Assistente»): aurora fill, glow and sparkle. Data, not a label check. */
  emphasis?: 'assistant'
  /** Header buttons only: the plugin's count hook (`NavItem.useBadge`), e.g. unread notifications. */
  useBadge?: () => HeaderBadge
}

export interface FrameSection {
  heading?: string
  links: FrameLink[]
}

/** Whether a menu entry is the current page: its path, or any page under it unless `end`. */
export function isLinkActive(link: FrameLink, pathname: string): boolean {
  return !!matchPath({ path: link.to, end: !!link.end }, pathname)
}
