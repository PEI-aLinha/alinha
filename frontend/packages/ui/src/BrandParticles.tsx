import { useMemo } from 'react'
import { Particles, ParticlesProvider } from '@tsparticles/react'
import type { Engine, ISourceOptions } from '@tsparticles/engine'
import { loadSlim } from '@tsparticles/slim'

const initEngine = (engine: Engine) => loadSlim(engine)

// Slow drifting network of points and lines (prototype OnboardingParticles).
const buildOptions = (color: string): ISourceOptions => ({
  fullScreen: { enable: false },
  background: { color: 'transparent' },
  fpsLimit: 60,
  detectRetina: true,
  particles: {
    number: { value: 55 },
    color: { value: color },
    opacity: { value: 0.4 },
    size: { value: { min: 1.5, max: 2.5 } },
    links: { enable: true, color, opacity: 0.16, distance: 150, width: 1 },
    move: { enable: true, speed: 0.35, outModes: { default: 'bounce' } },
  },
  interactivity: {
    events: { onHover: { enable: true, mode: 'grab' } },
    modes: { grab: { distance: 160, links: { opacity: 0.35 } } },
  },
})

/** Animated background of the brand panel. Loaded lazily by BrandBackdrop: keep it out of the main bundle. */
export default function BrandParticles({ color }: { color: string }) {
  const options = useMemo(() => buildOptions(color), [color])
  // A new container per colour (key and id): tsParticles neither repaints existing particles when the options change
  // nor replaces a container whose id it already holds.
  const id = `brand-particles-${color.replace(/[^a-z0-9]/gi, '')}`
  return (
    <ParticlesProvider init={initEngine}>
      <Particles id={id} key={id} options={options} className="absolute inset-0" />
    </ParticlesProvider>
  )
}
