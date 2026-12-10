/** Where the assistant is, relative to the area, and how to build an area-aware path (`/org/<org>/...`, `/portfolio/<org>/...`). */

const AREAS = ['/org', '/portfolio'] as const

/** `/org/acme/risks?x=1` -> `risks`; undefined outside an organization's pages. */
export function pageRoute(pathname: string, orgSlug: string | undefined): string | undefined {
  if (!orgSlug) return undefined
  for (const area of AREAS) {
    const prefix = `${area}/${orgSlug}/`
    if (pathname.startsWith(prefix)) return pathname.slice(prefix.length).replace(/\/+$/, '') || undefined
  }
  return undefined
}

/** The area the person is in (a consultant under `/portfolio/<org>/...`, everyone else under `/org/<org>/...`). */
export function areaBase(pathname: string): '/org' | '/portfolio' {
  return pathname === '/portfolio' || pathname.startsWith('/portfolio/') ? '/portfolio' : '/org'
}

/** The page of the action (`assets`) in the current area and organization. */
export function areaPath(pathname: string, orgSlug: string, route: string): string {
  return `${areaBase(pathname)}/${orgSlug}/${route.replace(/^\/+/, '')}`
}
