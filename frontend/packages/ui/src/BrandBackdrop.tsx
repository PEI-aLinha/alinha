import { lazy, Suspense, useSyncExternalStore } from 'react'

const BrandParticles = lazy(() => import('./BrandParticles'))

const REDUCED_MOTION = '(prefers-reduced-motion: reduce)'
/** No matchMedia (jsdom, very old browsers): nothing to ask, so stay still. */
const motionQuery = () => (typeof window.matchMedia === 'function' ? window.matchMedia(REDUCED_MOTION) : null)
const subscribeMotion = (onChange: () => void) => {
  const mq = motionQuery()
  mq?.addEventListener('change', onChange)
  return () => mq?.removeEventListener('change', onChange)
}
const useReducedMotion = () => useSyncExternalStore(subscribeMotion, () => motionQuery()?.matches ?? true)

// Still network of points and lines: shown while the animation loads and when motion is reduced
// (prototype OnboardingLayout, fixed coordinates, viewBox 500×900).
const NODES: ReadonlyArray<readonly [number, number]> = [
  [195, 32], [322, 48], [80, 112], [150, 138], [292, 120], [368, 88], [420, 132], [342, 150],
  [92, 248], [64, 330], [200, 335], [234, 316], [372, 310], [492, 380], [305, 402], [150, 488],
  [258, 465], [210, 580], [160, 548], [316, 548], [42, 468], [428, 474], [212, 666], [404, 676],
  [26, 645], [242, 740], [428, 720], [372, 856],
]
const EDGES: ReadonlyArray<readonly [number, number]> = [
  [0, 1], [0, 3], [0, 2], [1, 5], [1, 4], [4, 6], [5, 6], [5, 7], [4, 7], [3, 4], [2, 3], [3, 8],
  [8, 9], [9, 10], [10, 11], [11, 12], [12, 13], [10, 14], [11, 14], [14, 16], [15, 16], [15, 17],
  [16, 17], [17, 18], [17, 19], [16, 19], [9, 20], [20, 15], [14, 21], [12, 21], [17, 22], [22, 25],
  [22, 23], [24, 25], [23, 26], [10, 18], [15, 18], [16, 21],
]

function Network() {
  return (
    <svg aria-hidden viewBox="0 0 500 900" preserveAspectRatio="xMidYMid slice" className="absolute inset-0 size-full">
      {EDGES.map(([a, b]) => (
        <line key={`${a}-${b}`} x1={NODES[a][0]} y1={NODES[a][1]} x2={NODES[b][0]} y2={NODES[b][1]} className="stroke-white" strokeOpacity={0.14} strokeWidth={1} />
      ))}
      {NODES.map(([x, y]) => <circle key={`${x}-${y}`} cx={x} cy={y} r={2} className="fill-white" fillOpacity={0.35} />)}
    </svg>
  )
}

/**
 * Background of the dark brand panel (Keycloak pages and the app's onboarding): a slow network of particles, or a
 * still drawing of it while the animation loads and when the person prefers reduced motion. Put it first inside a
 * `relative`/`overflow-hidden` panel and give the panel's other children `relative`, so they stay on top.
 * `color` is the on-brand colour as a CSS colour value: tsParticles draws on a canvas and cannot read tokens.
 */
export function BrandBackdrop({ color }: { color: string }) {
  const reducedMotion = useReducedMotion()
  if (reducedMotion) return <Network />
  return (
    <Suspense fallback={<Network />}>
      <BrandParticles color={color} />
    </Suspense>
  )
}
