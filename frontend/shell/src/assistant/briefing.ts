import { useApiQuery } from '@alinha/plugin-sdk'

/**
 * The consultant's briefing of the client they are looking at (GET /api/assistant/briefing, permission
 * `conversation:review`, tenant from `X-Alinha-Tenant`). Local types until the backend contract lands in the generated
 * api-client: then replace them with `components['schemas'][...]`, as `api.ts` does.
 */
export type BriefingStatus = 'ok' | 'attention' | 'none'

export interface BriefingItem {
  label: string
  value: string
  /** A page of the client area, relative to it (`risks` is `/portfolio/:org/risks`). */
  route?: string
}

export interface BriefingSection {
  id: string
  title: string
  status: BriefingStatus
  items: BriefingItem[]
}

export interface BriefingAction {
  label: string
  reason: string
  route?: string
}

export interface ClientBriefing {
  organizationName: string
  generatedAt: string
  sections: BriefingSection[]
  nextActions: BriefingAction[]
}

export const BRIEFING_PATH = '/assistant/briefing'
const STALE_MS = 60_000
const MAX_TITLE_IN_QUESTION = 120

/** One briefing per client: the key carries the organization, so changing client never shows the previous one. */
export function useClientBriefing(organizationId: string | undefined, enabled = true) {
  return useApiQuery<ClientBriefing>(['assistant', 'briefing', organizationId ?? ''], BRIEFING_PATH, {
    enabled: enabled && organizationId !== undefined,
    staleTime: STALE_MS,
  })
}

/** How many sections ask for the consultant's attention. */
export const attentionCount = (briefing: ClientBriefing): number =>
  briefing.sections.filter((s) => s.status === 'attention').length

/** The one line shown while the briefing is collapsed. */
export function briefingSummary(briefing: ClientBriefing): string {
  const attention = attentionCount(briefing)
  if (attention > 0) return `${attention} para ver`
  return briefing.sections.some((s) => s.status === 'ok') ? 'Sem alertas' : 'Sem dados'
}

const SAFE_ROUTE = /^[A-Za-z0-9][A-Za-z0-9\-_/]*(\?[A-Za-z0-9\-_=&.%]*)?$/

/**
 * The link to a briefing route in the client's area, or undefined when the route is not a plain relative path (the
 * briefing is data from the server: it may never send the consultant to another site or out of the client).
 */
export function briefingHref(slug: string, route: string | undefined): string | undefined {
  const clean = route?.replace(/^\/+/, '')
  if (!clean || clean.split('/').includes('..') || !SAFE_ROUTE.test(clean)) return undefined
  return `/portfolio/${slug}/${clean}`
}

/** The question a section turns into when the consultant asks the assistant about it (never sent by itself). */
export const questionAbout = (section: BriefingSection): string =>
  `Explica o ponto «${section.title.slice(0, MAX_TITLE_IN_QUESTION)}» deste cliente e o que devo fazer.`
