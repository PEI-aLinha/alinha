/**
 * A browser may restore the last rendered page from its back/forward cache (bfcache), for example after signing out
 * and pressing Back. That page would show personal data without asking the BFF anything, so a restored page is
 * reloaded and goes through the session gate again (alinha#303).
 * @return a function that stops listening.
 */
export function reloadWhenRestored(
  target: Pick<EventTarget, 'addEventListener' | 'removeEventListener'> = window,
  reload: () => void = () => window.location.reload(),
): () => void {
  const onPageShow = (event: Event) => {
    if ((event as PageTransitionEvent).persisted) reload()
  }
  target.addEventListener('pageshow', onPageShow)
  return () => target.removeEventListener('pageshow', onPageShow)
}
