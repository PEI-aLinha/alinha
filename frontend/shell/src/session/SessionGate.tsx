import { createContext, useContext, useEffect, useMemo, useState, type ReactNode } from 'react'
import { Navigate, Outlet, useLocation } from 'react-router'
import { useQuery } from '@tanstack/react-query'
import type { MeDto } from '@alinha/api-client'
import { ApiError } from '@alinha/plugin-sdk'
import { ErrorPage, LoadingPage, LoginFailedPage } from '../pages/StatusPages'
import { login, reauthentication } from './login'
import { fetchMe } from './me'
import { isConsultant, makeCan, needsOnboarding, type Can } from './permissions'

export interface Session {
  me: MeDto
  can: Can
  isConsultant: boolean
}

const SessionContext = createContext<Session | null>(null)

export function useSession(): Session {
  const session = useContext(SessionContext)
  if (!session) throw new Error('useSession() called outside SessionGate')
  return session
}

export const ME_QUERY_KEY = ['session', 'me'] as const

const isUnauthenticated = (error: unknown) => error instanceof ApiError && error.status === 401

/** Sends the browser to the login page once, unless it has just been there (no redirect loop). */
function GoToLogin() {
  const [loopDetected] = useState(() => login.recentlyAttempted())
  useEffect(() => {
    if (!loopDetected) login.go()
  }, [loopDetected])
  if (loopDetected) return <LoginFailedPage onRetry={() => { login.reset(); login.go() }} />
  return <LoadingPage label="A abrir a página de entrada…" />
}

function SessionReady({ me, children }: { me: MeDto; children: ReactNode }) {
  const { key } = useLocation()
  // Once per session: go back to the page the person was opening before the login, then forget it, so later
  // navigation is never pulled back there. The pages are not rendered until then: a page's own redirect (such as
  // "/" → the first onboarding page) would otherwise race this one, and win when StrictMode runs effects twice
  // (organization#45). Read while rendering (pure), forgotten after the commit.
  const [returnTo, setReturnTo] = useState(() => login.returnPath())
  const [startKey] = useState(key)
  useEffect(() => login.succeeded(), [])
  useEffect(() => {
    if (key !== startKey) setReturnTo(null)
  }, [key, startKey])
  // A re-authentication is only "pending" while the account still has no organization (see OnboardingLayout).
  useEffect(() => {
    if (!needsOnboarding(me.roles, me.organizations)) reauthentication.forget()
  }, [me])
  const session = useMemo<Session>(() => ({ me, can: makeCan(me.permissions), isConsultant: isConsultant(me.roles) }), [me])
  if (returnTo) return <Navigate to={returnTo} replace />
  return <SessionContext.Provider value={session}>{children}</SessionContext.Provider>
}

/** Root route element: loads the session from /api/me before showing any page. */
export function SessionGate({ children = <Outlet /> }: { children?: ReactNode }) {
  const me = useQuery({ queryKey: ME_QUERY_KEY, queryFn: () => fetchMe(), retry: false, staleTime: Infinity })
  if (me.isPending) return <LoadingPage label="A preparar a sua sessão…" />
  if (me.isError && isUnauthenticated(me.error)) return <GoToLogin />
  // A re-check that fails for another reason (e.g. a passing 503) keeps the session already loaded,
  // so the page stays; the error page only shows when there has never been a session.
  if (me.data) return <SessionReady me={me.data}>{children}</SessionReady>
  return <ErrorPage onRetry={() => me.refetch()} />
}
