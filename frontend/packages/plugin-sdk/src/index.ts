/**
 * Contract between the frontend shell and the plugins.
 * The frontend counterpart of the backend plugin-api.
 */
import { createContext, useContext, type ComponentType } from 'react'
import type { RouteObject } from 'react-router'

/** Application area where a plugin's routes are mounted. */
export type Area =
  | 'client'      // /org/:org/<path>        — designated responsible person and analysts
  | 'consultant'  // /portfolio/:org/<path>  — consultant (service provider), for one client organization
  | 'portfolio'   // /portfolio/<path>       — consultant, across all their clients (no organization; ADR 0006)
  | 'onboarding'  // /onboarding/<path>      — full page, no organization yet (a `registrant` setting one up)

/** Areas with a menu. The onboarding is a full page with no menu, so it takes no menu entries. */
export type NavArea = Exclude<Area, 'onboarding'>

export interface NavItem {
  /** Visible text — in Portuguese (UI requirement). */
  label: string
  /**
   * Path relative to the area in English (e.g. 'assets' → /org/:org/assets). `integrations` itself is reserved for
   * the shell's «Integrações» page (the app refuses to start otherwise): an evidence provider uses
   * `integrations/<id>`, which the shell lists on that page instead of the side menu.
   */
  path: string
  area: NavArea
  icon?: ComponentType<{ className?: string }>
  /**
   * RBAC resource required to see the entry (e.g. 'asset'); checked as `<resource>:<action>`. Without it every role
   * of the area sees the entry, so set it: the shell's tests require it on every plugin entry and route, except the
   * pages they allow-list as open to every role (alinha#209).
   */
  resource?: string
  /** Defaults to 'read'. Use the same action as the route's `handle.action`, so menu and page agree. */
  action?: string
  /** Menu order (lower first). */
  order?: number
  /** Shorter text for the mobile tab bar, where the full label would wrap (e.g. «Tarefas» for «As minhas tarefas»). */
  shortLabel?: string
  /**
   * Position in the mobile tab bar (lower first). The bar keeps four entries and puts the rest under «Mais», so the
   * entries a person uses most should have one; the others follow in menu order.
   */
  mobileOrder?: number
  /**
   * `menu` (default): an entry of the side menu. `header`: an icon button at the top of every page of the area, for
   * something each person checks from anywhere (the notifications bell). A header entry needs an `icon`; `label`
   * names the button for screen readers and its tooltip.
   */
  placement?: 'menu' | 'header'
  /**
   * Header entries only: a hook returning the count to show on the button (e.g. unread notifications). It runs
   * inside the area's host, so it may call `useApiQuery`. The count also goes into the button's accessible name
   * ("Notificações: 3 por ler"), and a polite live region announces when it changes.
   *
   * Contract:
   * - The shell calls it **once per page** (not once per desktop/mobile copy of the header) and passes the result to
   *   every copy, so it may hold its own query without relying on deduplication.
   * - Freshness is the plugin's job: the shell never refetches. Poll (`refetchInterval`) for changes made elsewhere,
   *   and invalidate the hook's query key after every write that changes the count (e.g. marking notices read).
   * - Return `{ isError: true }` when the count cannot be read: the shell then shows no number (never a misleading 0)
   *   and says the count is unavailable. `count` undefined (still loading) or 0 shows no badge.
   */
  useBadge?: () => HeaderBadge
}

/** What a header entry's `useBadge` returns. */
export interface HeaderBadge {
  /** How many; undefined while unknown (first load). */
  count?: number
  /** The count could not be read. */
  isError?: boolean
}

/**
 * What the shell reads from a plugin route's `handle`.
 * With `resource`, the shell shows its "no access" page unless the user has `<resource>:<action>`.
 */
export interface RouteHandle {
  /** Page title, in Portuguese. */
  title?: string
  resource?: string
  /** Defaults to 'read'. */
  action?: string
}

/** One result a plugin adds to the shell's search (⌘K), for content the person can open: an asset, a risk, a question. */
export interface SearchEntry {
  /** Unique inside the plugin. */
  id: string
  /** Visible text, in Portuguese: what the person types to find it. */
  label: string
  /** Secondary text (the kind of thing, or where it belongs). Also searched. */
  hint?: string
  /** The heading it is listed under (e.g. «Ativos»). */
  group: string
  /** Path relative to the organization's area, like `NavItem.path` (e.g. `risks?risk=<id>`). */
  to: string
}

/** What the shell passes to a widget: whether it is open, and how to open or close it. */
export interface WidgetProps {
  open: boolean
  onOpenChange: (open: boolean) => void
}

/**
 * Something a plugin shows on every page of an area, over the page instead of in it (the assistant's chat, #350).
 * The shell mounts `Component` once per page, inside the area's host (so it may call `useHost()` and `useApiQuery`),
 * and keeps whether it is open. With a `launcher`, the shell adds an icon button to the header that opens and closes
 * it; the widget may also open itself (e.g. from a link in a notification) through `onOpenChange`.
 */
export interface PluginWidget {
  /** Unique inside the plugin. */
  id: string
  areas: NavArea[]
  /** RBAC resource required to see the widget and its button, checked as `<resource>:<action>`. */
  resource: string
  /** Defaults to 'read'. */
  action?: string
  Component: ComponentType<WidgetProps>
  /** The header button: `label` names it for screen readers and shows as its tooltip. */
  launcher?: { label: string; icon: ComponentType<{ className?: string }> }
}

export interface FrontendPlugin {
  /** Same as the id in plugin.yaml and in the backend. */
  id: string
  name: string
  routes: Partial<Record<Area, RouteObject[]>>
  nav?: NavItem[]
  /** Shown on every page of the listed areas (see `PluginWidget`). */
  widgets?: PluginWidget[]
  /**
   * Content for the search (⌘K): a React hook, run inside the host only while the search is open and an organization's
   * page is on screen, so it may call `useHost()` and load data. Return what the person may open (check `can`); entries
   * only show once something is typed. Return an empty list while loading.
   */
  useSearchEntries?: () => SearchEntry[]
  /**
   * Runs when the person signs out, before the session ends: forget whatever the plugin keeps in this browser
   * (drafts with personal data, caches). Must be quick and synchronous; an error is logged and ignored.
   */
  onSignOut?: () => void
}

/** Lets TypeScript validate the object each plugin exports. */
export function definePlugin(plugin: FrontendPlugin): FrontendPlugin {
  return plugin
}

/** The organization (tenant) the current page works on. */
export interface HostOrganization {
  /** Tenant UUID. */
  id: string
  /** Used in URLs (/org/:org, /portfolio/:org). */
  slug: string
  name: string
}

/** One invalid field of a request: `field` is the JSON path (e.g. `address.postalCode`), `message` is for the user. */
export interface FieldProblem {
  field: string
  message: string
}

/**
 * RFC 9457 Problem Details as the backend sends them (ADR 0003). The platform's own errors carry a Portuguese
 * `detail` that is safe to show, but only trust it for the `code`s and statuses a page handles: a framework or
 * gateway error can carry English or technical text. `detail` may also be empty.
 */
export interface Problem {
  title?: string
  detail?: string
  /** Stable machine code, e.g. `VALIDATION_FAILED`, `NIF_ALREADY_REGISTERED`. */
  code?: string
  errors?: FieldProblem[]
}

/** What else the error response said, beyond its status and Problem Details body. */
export interface ApiErrorResponse {
  /** `Retry-After` in seconds. */
  retryAfter?: number
  /** It had a body that is not Problem Details (a gateway or framework page): the status alone explains nothing. */
  hasForeignBody?: boolean
}

/**
 * A failed call to /api. `status` is the HTTP status (403: no permission, 404: not found, ...).
 * `problem` is the response's Problem Details body, when it had one; read `problem.detail` to show the server's
 * message. `message` is always `HTTP <status> on <path>`, for logs, never for the user. `retryAfter` is the
 * response's `Retry-After` in seconds, when it had one; `errorMessage` says it for a plain 429 or 503.
 */
export class ApiError extends Error {
  readonly status: number
  readonly path: string
  readonly problem?: Problem
  readonly retryAfter?: number
  readonly hasForeignBody?: boolean

  constructor(status: number, path: string, message?: string, problem?: Problem, response: ApiErrorResponse = {}) {
    super(message ?? `HTTP ${status} on ${path}`)
    this.name = 'ApiError'
    this.status = status
    this.path = path
    this.problem = problem
    this.retryAfter = response.retryAfter
    this.hasForeignBody = response.hasForeignBody
  }
}

/** What the shell provides to plugins (session, tenant, permissions). */
export interface PluginHost {
  /** Tenant UUID of the current organization; null outside an organization (e.g. the portfolio). */
  tenantId: string | null
  organization: HostOrganization | null
  /**
   * Every organization the user may work on: a consultant's whole portfolio, or a client user's own one. A page
   * across the portfolio uses it for each client's name and link (`/portfolio/<slug>`). The shell always sets it;
   * it is optional only so host mocks written before it keep compiling.
   */
  organizations?: readonly HostOrganization[]
  user: { id: string; name: string; roles: string[] } | null
  /** Whether the user has `<resource>:<action>` (action defaults to 'read'). */
  can: (resource: string, action?: string) => boolean
  /**
   * fetch to /api with the BFF session (HttpOnly cookie) and the current organization.
   * Throws [ApiError] when the response is not 2xx. On a 401 the shell checks the session again (`/api/me`):
   * only if that also answers 401 does the user go to the login page; otherwise this call just fails.
   */
  api: <T>(path: string, init?: RequestInit) => Promise<T>
  /**
   * Gets the session a fresh token, without leaving the page. Use it when the backend changed the account's roles or
   * organization (e.g. right after registering an organization, ADR 0004): until then `/api/me` still shows the old
   * session. Once it resolves the shell has the new session, re-routes where needed (an account that now has an
   * organization leaves the onboarding) and, when given, goes to `returnTo` (a same-origin path). A plugin that does not
   * know the new organization's address yet passes `'/?to=<page>'` (e.g. `'/?to=organization/scope'`): the shell opens
   * that page inside the person's organization.
   * Rejects with [ApiError] or [NetworkError] when the refresh fails; show it with `errorMessage`. Only when the
   * session can no longer be refreshed (expired) does the person sign in again, which leaves the page.
   */
  reauthenticate: (returnTo?: string) => Promise<void>
}

export const PluginHostContext = createContext<PluginHost | null>(null)

export function useHost(): PluginHost {
  const host = useContext(PluginHostContext)
  if (!host) throw new Error('useHost() called outside PluginHostContext — the shell did not mount the host.')
  return host
}

export { useApiQuery, useApiMutation, type ApiMethod, type UseApiMutationOptions } from './query'
export {
  useUserNames,
  SYSTEM_SUBJECT,
  SYSTEM_NAME,
  REMOVED_USER_NAME,
  UNKNOWN_USER_NAME,
  MAX_SUBJECTS_PER_CALL,
  type UseUserNames,
  type UserName,
  type UserNameKind,
} from './userNames'
export {
  errorMessage, fieldErrors, isAiUnavailable, AI_UNAVAILABLE, isPermissionRefusal, isStalePage, ERROR_MESSAGES, NetworkError,
} from './errors'
export { rememberReturnPath, takeReturnPath, peekReturnPath, forgetReturnPath, RESUME_PATH, RESUME_MAX_AGE_MS } from './resume'
export {
  formatDate,
  formatDateTime,
  formatRelativeTime,
  formatNumber,
  formatPercent,
  formatCurrency,
  LOCALE,
  TIME_ZONE,
  EMPTY_VALUE,
  type DateInput,
} from './format'
