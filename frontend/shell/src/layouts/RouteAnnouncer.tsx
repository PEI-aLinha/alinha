import { useEffect, useRef, useState } from 'react'
import { useLocation, useMatches } from 'react-router'
import type { RouteHandle } from '@alinha/plugin-sdk'

const APP_NAME = 'aLinha'
/** Pages load lazily: wait this long for the heading to show up before giving up on moving focus to it. */
const HEADING_WAIT_MS = 3_000

const headingOf = () => document.querySelector<HTMLElement>('main h1, [role="main"] h1')

const textOf = (heading: HTMLElement | null) => heading?.textContent?.trim() || undefined

/**
 * The route's `handle.title`, if any. The page's own heading is read only after the commit, in the effect: during the
 * render the DOM still holds the page being left.
 */
function routeTitle(matches: ReturnType<typeof useMatches>): string | undefined {
  for (let i = matches.length - 1; i >= 0; i--) {
    const title = (matches[i]?.handle as RouteHandle | undefined)?.title
    if (title) return title
  }
  return undefined
}

/**
 * Tells the browser and assistive technology that the page changed (WCAG 2.4.2, 4.1.3):
 * `document.title` becomes "<page> · <scope> · aLinha", and after a navigation a polite live region announces the
 * page and focus moves to its `h1`, so a keyboard or screen reader user starts at the top of the new page.
 * Nothing is announced or focused for the first page, which the browser already reads on load.
 */
export function RouteAnnouncer({ scope }: { scope?: string }) {
  const { pathname } = useLocation()
  const matches = useMatches()
  const [announcement, setAnnouncement] = useState('')
  const previous = useRef<string | null>(null)
  // The heading of the page on screen: after a navigation, the same element with the same text is the old page's.
  const shown = useRef<{ heading: HTMLElement | null; text?: string }>({ heading: null })

  const handleTitle = routeTitle(matches)

  useEffect(() => {
    const navigated = previous.current !== null && previous.current !== pathname
    previous.current = pathname
    const left = navigated ? shown.current : null
    let stop = () => {}

    const apply = () => {
      const found = headingOf()
      const heading = left && found === left.heading && textOf(found) === left.text ? null : found
      const title = handleTitle ?? textOf(heading)
      if (heading) shown.current = { heading, text: textOf(heading) }
      if (!title) return false
      document.title = [title, scope, APP_NAME].filter(Boolean).join(' · ')
      if (navigated) {
        setAnnouncement(title)
        if (heading) {
          heading.tabIndex = -1
          heading.focus({ preventScroll: false })
        }
      }
      // Keep waiting for a lazy page's heading before moving focus; a title from the route is enough for the rest.
      return !navigated || heading !== null
    }

    if (!apply()) {
      const observer = new MutationObserver(() => {
        if (apply()) stop()
      })
      observer.observe(document.body, { childList: true, subtree: true })
      const timer = window.setTimeout(() => stop(), HEADING_WAIT_MS)
      stop = () => {
        observer.disconnect()
        window.clearTimeout(timer)
      }
    }
    return () => stop()
  }, [pathname, handleTitle, scope])

  return <div role="status" aria-live="polite" aria-atomic="true" className="sr-only">{announcement}</div>
}
