import { useEffect, useRef, useState, type ReactNode } from 'react'
import { cn } from './cn'

/**
 * Grows and shrinks to its content instead of jumping: what sits below it slides to its new place over a fraction of
 * a second, so the page never lurches when an answer opens, is replaced or gets longer. Measures the content with a
 * ResizeObserver and animates `height` only (no layout thrash); without one (old browsers, tests) it is plain `auto`.
 * Clips only while it moves, so shadows and halos around the content are not cut off at rest.
 */
export function SmoothHeight({ children, className }: { children: ReactNode; className?: string }) {
  const inner = useRef<HTMLDivElement>(null)
  const [height, setHeight] = useState<number | undefined>(undefined)
  const [moving, setMoving] = useState(false)
  const settle = useRef<ReturnType<typeof setTimeout>>(undefined)

  useEffect(() => {
    const el = inner.current
    if (!el || typeof ResizeObserver === 'undefined') return
    const watcher = new ResizeObserver(([entry]) => {
      const next = Math.round(entry.borderBoxSize?.[0]?.blockSize ?? entry.contentRect.height)
      setHeight((previous) => {
        if (previous === next) return previous
        if (previous !== undefined) {
          setMoving(true)
          clearTimeout(settle.current)
          settle.current = setTimeout(() => setMoving(false), 420)
        }
        return next
      })
    })
    watcher.observe(el)
    return () => { watcher.disconnect(); clearTimeout(settle.current) }
  }, [])

  return (
    <div className={cn('smooth-height', className)} data-moving={moving} style={height === undefined ? undefined : { height }}>
      <div ref={inner}>{children}</div>
    </div>
  )
}
