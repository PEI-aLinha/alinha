import { createContext, useContext } from 'react'

/**
 * True inside the narrow pane the assistant opens beside the chat. A page shown there is compact: the shared
 * `PageHeader` renders nothing (the pane's own title bar names the page and offers «open in full page»).
 */
export const PaneModeContext = createContext(false)

export const usePaneMode = () => useContext(PaneModeContext)
