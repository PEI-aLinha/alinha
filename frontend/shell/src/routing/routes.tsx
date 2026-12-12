import { useEffect, useState } from 'react'
import { Navigate, useLocation, useParams, useSearchParams, type RouteObject } from 'react-router'
import { forgetReturnPath, peekReturnPath, type FrontendPlugin, type NavArea } from '@alinha/plugin-sdk'
import { AssistantPage } from '../assistant/AssistantPage'
import { PortfolioAssistantPage } from '../assistant/portfolio/PortfolioAssistantPage'
import { CHAT_PARAM } from '../assistant/useAssistantChat'
import { ClientLayout } from '../layouts/ClientLayout'
import { ConsultantLayout, PortfolioPage } from '../layouts/ConsultantLayout'
import { OnboardingLayout } from '../layouts/OnboardingLayout'
import { IntegrationsPage } from '../pages/IntegrationsPage'
import { ForbiddenPage, NotFoundPage, RouteErrorPage, StatusPage } from '../pages/StatusPages'
import { SessionGate, useSession } from '../session/SessionGate'
import { isClientUser, needsOnboarding } from '../session/permissions'
import { AREA_BASE } from './areaBase'
import {
  ASSISTANT_PATH, INTEGRATIONS_PATH, RequirePermission, checkReservedPaths, integrationNav, pluginNav, pluginRoutes,
} from './plugins'

export { AREA_BASE }

/**
 * Plugin pages across the whole portfolio share `/portfolio/` with one client's pages (`/portfolio/:org`), so their
 * first segment must be a fixed word: React Router then prefers it to `:org` (ADR 0006). An index route would
 * replace the client list, and a dynamic or splat first segment would swallow every client. Both are plugin bugs,
 * so they stop the app at start-up instead of showing up as a wrong page later.
 */
export function checkPortfolioRoutes(plugins: readonly FrontendPlugin[]): void {
  for (const plugin of plugins) {
    for (const route of plugin.routes.portfolio ?? []) {
      const first = route.path?.split('/').find((s) => s !== '')
      // The shell's own portfolio page (ADR 0028) lives there.
      if (first === ASSISTANT_PATH) {
        throw new Error(`Plugin "${plugin.id}": '${ASSISTANT_PATH}' is reserved at /portfolio for the shell's portfolio assistant. See ADR 0028.`)
      }
      if (route.index || !first || first.startsWith(':') || first.includes('*')) {
        throw new Error(
          `Plugin "${plugin.id}": a portfolio route needs a fixed first path segment (e.g. 'overview'), got ` +
            `${route.index ? 'an index route' : `'${route.path ?? ''}'`}. See ADR 0006.`,
        )
      }
    }
  }
}

const isStaticPath = (path: string) => !path.split('/').some((s) => s.startsWith(':') || s.includes('*'))

const joinPath = (prefix: string, path: string) => (prefix ? `${prefix}/${path}` : path)

/**
 * The first route with a static path that shows a page, looking inside pathless layout routes and joining nested
 * paths. A route with children only shows a page of its own through an index child; otherwise the address goes to
 * its first static child. Routes with a dynamic segment (`:step`) or a splat are skipped: there is no value to put
 * in the address.
 */
function firstStaticPath(routes: readonly RouteObject[], prefix = ''): string | undefined {
  for (const route of routes) {
    if (route.index) continue
    if (!route.path) {
      const nested = firstStaticPath(route.children ?? [], prefix)
      if (nested) return nested
      continue
    }
    if (!isStaticPath(route.path)) continue
    const path = joinPath(prefix, route.path)
    const children = route.children ?? []
    if (children.length === 0 || children.some((child) => child.index)) return path
    const nested = firstStaticPath(children, path)
    if (nested) return nested
  }
  return undefined
}

/** Path of the first plugin onboarding page (e.g. 'organization'), if a plugin has one. */
export function firstOnboardingPath(plugins: readonly FrontendPlugin[]): string | undefined {
  return firstStaticPath(plugins.flatMap((p) => p.routes.onboarding ?? []))
}

/** A page path like `organization/scope`; anything else (a slash first, `..`, a scheme) is ignored. */
const PAGE_PATH = /^[a-z0-9-]+(\/[a-z0-9-]+)*$/

/** `?to=<page>` on "/": the page to open inside the user's organization, for a plugin that cannot know its slug yet. */
function pageParam(search: string): string | null {
  const page = new URLSearchParams(search).get('to')
  return page && PAGE_PATH.test(page) ? page : null
}

/**
 * "/": the consultant goes to the portfolio, a client user to their organization (to the page in `?to=`, if any), and a
 * new account that has not registered its organization yet to the onboarding.
 */
export function HomeRedirect({ plugins }: { plugins: readonly FrontendPlugin[] }) {
  const { me, isConsultant } = useSession()
  const { search } = useLocation()
  if (isConsultant) return <Navigate to="/portfolio" replace />
  const [own] = me.organizations
  if (isClientUser(me.roles) && own) {
    const page = pageParam(search)
    return <Navigate to={`/org/${encodeURIComponent(own.slug)}${page ? `/${page}` : ''}`} replace />
  }
  const onboarding = firstOnboardingPath(plugins)
  if (needsOnboarding(me.roles, me.organizations) && onboarding) return <Navigate to={`${AREA_BASE.onboarding}/${onboarding}`} replace />
  return (
    <ForbiddenPage title="A sua conta ainda não está pronta">
      A sua conta ainda não está associada a nenhuma organização. Fale com o responsável da sua organização ou com o suporte.
    </ForbiddenPage>
  )
}

/**
 * `/resume`: back from an outside page that can only return to one fixed address (a GitHub App's Callback URL), to the
 * page the plugin remembered with `rememberReturnPath`, keeping the query string. Nothing remembered: home.
 */
export function ResumeRedirect() {
  const { search } = useLocation()
  // Read while rendering (pure), forget after the commit: React may render more than once, or drop a render.
  const [path] = useState(() => peekReturnPath())
  useEffect(() => forgetReturnPath(), [])
  return <Navigate to={path ? `${path}${search}` : '/'} replace />
}

/**
 * Landing page of an organization: the conversation a `?chat=` link names, else the first menu entry, else the Integrações page when the user only sees evidence
 * providers (they are not in pluginNav), else a short note.
 */
function AreaHome({ plugins, area }: { plugins: readonly FrontendPlugin[]; area: NavArea }) {
  const { can } = useSession()
  const { org = '' } = useParams()
  const base = `${AREA_BASE[area]}/${encodeURIComponent(org)}`
  const [params] = useSearchParams()
  const chat = params.get(CHAT_PARAM)
  // Notifications link to the area with `?chat=<id>`: the conversation opens on «Assistente».
  if (chat && can('conversation', 'read')) return <Navigate to={`${base}/${ASSISTANT_PATH}/${encodeURIComponent(chat)}`} replace />
  const [first] = pluginNav(plugins, area, can)
  if (first) return <Navigate to={`${base}/${first.path}`} replace />
  if (integrationNav(plugins, area, can).length > 0) return <Navigate to={`${base}/${INTEGRATIONS_PATH}`} replace />
  return <StatusPage title="Ainda não há páginas disponíveis">Quando houver páginas para o seu perfil, aparecem no menu.</StatusPage>
}

const areaChildren = (plugins: readonly FrontendPlugin[], area: NavArea): RouteObject[] => [
  { index: true, element: <AreaHome plugins={plugins} area={area} /> },
  { path: INTEGRATIONS_PATH, element: <IntegrationsPage plugins={plugins} area={area} /> },
  {
    // One route for both addresses, so the page stays mounted while the conversation changes.
    path: `${ASSISTANT_PATH}/:conversationId?`,
    element: <RequirePermission resource="conversation" action="read"><AssistantPage plugins={plugins} /></RequirePermission>,
    handle: { title: 'Assistente' },
  },
  ...pluginRoutes(plugins, area),
  { path: '*', element: <NotFoundPage /> },
]

/**
 * The whole route tree. Routes come from the plugins: no plugin is referenced by hand here.
 *   /org/:org/<path>        client area (plugins' `client` routes, and the shell's `assistant/:conversationId?`)
 *   /portfolio              consultant portfolio (client list)
 *   /portfolio/<path>       consultant pages across all clients (plugins' `portfolio` routes; fixed first segment)
 *   /portfolio/:org/<path>  consultant area for one client (plugins' `consultant` routes)
 *   /onboarding/<path>      new account registering its organization (plugins' `onboarding` routes)
 *   /resume                 back from an outside page to the page a plugin remembered (ResumeRedirect)
 */
export function createRoutes(plugins: readonly FrontendPlugin[]): RouteObject[] {
  checkPortfolioRoutes(plugins)
  checkReservedPaths(plugins)
  return [
    {
      path: '/',
      element: <SessionGate />,
      errorElement: <RouteErrorPage />,
      children: [
        { index: true, element: <HomeRedirect plugins={plugins} /> },
        {
          path: 'org/:org',
          element: <ClientLayout plugins={plugins} />,
          errorElement: <RouteErrorPage />,
          children: areaChildren(plugins, 'client'),
        },
        {
          path: 'portfolio',
          element: <ConsultantLayout plugins={plugins} />,
          errorElement: <RouteErrorPage />,
          // No '*' here: an unknown /portfolio/<x> is a client slug and goes to `portfolio/:org` below.
          children: [
            { index: true, element: <PortfolioPage /> },
            {
              // Fixed word, so it wins over `:org`; the consultant's read-only assistant across all clients (ADR 0028).
              path: `${ASSISTANT_PATH}/:conversationId?`,
              element: <RequirePermission resource="portfolio" action="read"><PortfolioAssistantPage /></RequirePermission>,
              handle: { title: 'Assistente da carteira' },
            },
            ...pluginRoutes(plugins, 'portfolio'),
          ],
        },
        {
          path: 'portfolio/:org',
          element: <ConsultantLayout plugins={plugins} />,
          errorElement: <RouteErrorPage />,
          children: areaChildren(plugins, 'consultant'),
        },
        {
          path: 'onboarding',
          element: <OnboardingLayout />,
          errorElement: <RouteErrorPage />,
          children: [
            { index: true, element: <Navigate to="/" replace /> },
            ...pluginRoutes(plugins, 'onboarding'),
            { path: '*', element: <NotFoundPage /> },
          ],
        },
        { path: 'resume', element: <ResumeRedirect /> },
        { path: '*', element: <NotFoundPage /> },
      ],
    },
  ]
}
