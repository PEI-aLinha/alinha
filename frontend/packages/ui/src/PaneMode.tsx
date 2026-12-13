import { createContext, useContext } from 'react'

/**
 * True inside the narrow pane the assistant opens beside the chat. A page shown there is compact: the shared
 * `PageHeader` renders nothing (the pane's own title bar names the page and offers «open in full page»).
 */
export const PaneModeContext = createContext(false)

export const usePaneMode = () => useContext(PaneModeContext)

/** Width in pixels of the pane's content box (0 until it is measured). Tailwind's `md:` measures the window, not the pane, so shared components read this instead. */
export const PaneWidthContext = createContext(0)

/** Below this width a table is a list of cards and a grid is a single column. */
export const PANE_COMPACT_BELOW = 640

/** True in the pane while it is narrower than {@link PANE_COMPACT_BELOW} (or not measured yet): the compact variants apply. */
export function usePaneCompact(): boolean {
  const inPane = usePaneMode()
  const width = useContext(PaneWidthContext)
  return inPane && (width === 0 || width < PANE_COMPACT_BELOW)
}
