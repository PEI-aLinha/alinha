import { useEffect, useState } from 'react'

const isMac = typeof navigator !== 'undefined' && /Mac|iPhone|iPad/.test(navigator.platform)
/** The modifier key as the person knows it, for hints. */
export const MOD_KEY = isMac ? '⌘' : 'Ctrl'

/** True when another dialog is open: the search does not open on top of a question that has the focus. */
export const anotherDialogOpen = () => !!document.querySelector('[role="dialog"], [role="alertdialog"]')

/** Opens and closes the search with ⌘K / Ctrl+K from any screen. */
export function useCommandMenu() {
  const [open, setOpen] = useState(false)
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (!(e.metaKey || e.ctrlKey) || e.key.toLowerCase() !== 'k') return
      e.preventDefault()
      setOpen((o) => (o ? false : !anotherDialogOpen()))
    }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [])
  return { open, setOpen }
}
