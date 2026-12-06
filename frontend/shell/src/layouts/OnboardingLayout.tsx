import { Suspense, useState, useSyncExternalStore } from 'react'
import { Navigate, Outlet, useLocation } from 'react-router'
import { errorMessage, useHost } from '@alinha/plugin-sdk'
import { BrandBackdrop, buttonClass, initialsOf, Logo, PanelSteps, Stepper } from '@alinha/ui'
import { AppearanceMenu } from '../appearance/AppearanceMenu'
import { useAppearance, type ResolvedTheme } from '../appearance/AppearanceProvider'
import { HostProvider } from '../host'
import { plugins } from '../plugins.generated'
import { RouteAnnouncer } from './RouteAnnouncer'
import { LoadingPage, StatusPage } from '../pages/StatusPages'
import { reauthentication } from '../session/login'
import { useSession } from '../session/SessionGate'
import { needsOnboarding } from '../session/permissions'
import { signOut } from '../session/signOut'

/**
 * Shown instead of the onboarding page when the account signed in again (after registering) but the token still has
 * no organization, e.g. the identity provider had not caught up yet. Showing the form again would only lead to a
 * second registration being refused. Signing out is offered here too, so nobody is stuck waiting (#191).
 */
function SessionNotUpdatedPage() {
  const { reauthenticate } = useHost()
  const [pending, setPending] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const retry = async () => {
    setPending(true)
    setError(null)
    try {
      await reauthenticate('/')
    } catch (e) {
      setError(errorMessage(e))
    } finally {
      setPending(false)
    }
  }
  return (
    <StatusPage
      title="Quase pronto"
      actions={(
        <>
          <button type="button" className={buttonClass({ variant: 'secondary' })} disabled={pending} onClick={() => void retry()}>
            {pending ? 'A verificar…' : 'Verificar novamente'}
          </button>
          <button type="button" className={buttonClass({ variant: 'ghost' })} onClick={() => signOut(plugins)}>
            Terminar sessão
          </button>
        </>
      )}
    >
      O registo da sua organização foi enviado, mas a sua sessão ainda não o mostra. Aguarde alguns segundos e verifique novamente.
      {error && <span role="alert" className="mt-2 block">{error}</span>}
    </StatusPage>
  )
}

/** The registration steps, as the Keycloak theme names them (#216): account and security are done by now. */
const FLOW_LABEL = 'Passos do registo'
// Always the last step: /onboarding is only reachable after Keycloak's account and security steps are done.
const CURRENT_STEP = 2
/** Someone invited joins a team that already exists: their last step is the team, not registering an organization. */
/** Colour of what sits on the brand panel, as --color-white in @alinha/ui theme.css: dark ink on the light dark-mode panel. */
const ON_BRAND: Record<ResolvedTheme, string> = { light: '#ffffff', dark: '#0d1716' }
const stepsFor = (pathname: string) =>
  ['Conta', 'Segurança', pathname.startsWith('/onboarding/invitation') ? 'Equipa' : 'Organização']

/**
 * /onboarding/<path> — full page, no menu and no organization, for a new account setting its organization up.
 * Anyone else goes back to "/", so the onboarding is only shown until the organization is registered.
 * Same layout as the Keycloak pages before it (#216): the brand panel with the registration steps on the left, the
 * page on the right; below `lg` the panel goes away and the steps sit above the page.
 */
export function OnboardingLayout() {
  const { me } = useSession()
  const { pathname } = useLocation()
  const { resolvedTheme } = useAppearance()
  const steps = stepsFor(pathname)
  const onboarding = needsOnboarding(me.roles, me.organizations)
  const reauthenticated = useSyncExternalStore(reauthentication.subscribe, () => reauthentication.recent())
  const notUpdated = onboarding && reauthenticated
  // Kept across reloads until the session has an organization (SessionGate forgets it then) or the window ends:
  // showing the form again would only lead to a second registration being refused.
  if (!onboarding) return <Navigate to="/" replace />
  return (
    <HostProvider organization={null}>
      <div className="flex min-h-dvh bg-paper text-ink">
        <RouteAnnouncer />
        <a href="#conteudo" className="sr-only focus:not-sr-only focus:fixed focus:left-4 focus:top-4 focus:z-[100] focus:rounded-[10px] focus:bg-brand focus:px-4 focus:py-2 focus:text-white">
          Saltar para o conteúdo
        </a>
        <aside className="sticky top-0 flex h-dvh w-[420px] shrink-0 flex-col justify-between overflow-hidden bg-brand-deep bg-gradient-to-br from-brand-deep via-brand/90 to-signal/75 px-11 pb-28 pt-14 max-lg:hidden">
          <BrandBackdrop color={ON_BRAND[resolvedTheme]} />
          <Logo className="relative h-10 bg-white" />
          <p aria-hidden className="relative text-[3.5rem] font-extrabold leading-[0.98] tracking-[-0.03em] text-white">Tudo<br />alinhado.</p>
          <div className="relative">
            <PanelSteps labels={steps} current={CURRENT_STEP} label={FLOW_LABEL} />
          </div>
        </aside>
        <div className="flex min-w-0 flex-1 flex-col px-10 pb-16 pt-6 max-md:px-5">
          <header className="flex items-center justify-between gap-4 lg:justify-end">
            <Logo className="h-8 lg:hidden" />
            <div className="flex items-center gap-2">
              <span className="text-[0.8125rem] font-bold max-sm:hidden">{me.user.name}</span>
              {/* The avatar opens the account menu, as on mobile in the app frame: appearance and sign-out (#191). */}
              <AppearanceMenu account={{ initials: initialsOf(me.user.name), name: me.user.name }} onSignOut={() => signOut(plugins)} />
            </div>
          </header>
          <div className="mx-auto flex w-full max-w-3xl flex-1 flex-col gap-7 pt-10">
            <div className="lg:hidden">
              <Stepper steps={steps.map((label) => ({ label }))} current={CURRENT_STEP} label={FLOW_LABEL} />
            </div>
            <main id="conteudo" tabIndex={-1} className="flex flex-1 flex-col gap-7 outline-none">
              {notUpdated ? <SessionNotUpdatedPage /> : <Suspense fallback={<LoadingPage />}><Outlet /></Suspense>}
            </main>
          </div>
        </div>
      </div>
    </HostProvider>
  )
}
