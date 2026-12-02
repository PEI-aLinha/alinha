import { ApiError, NetworkError, errorMessage } from '@alinha/plugin-sdk'
import type { ReactNode } from 'react'
import { CloudOff } from 'lucide-react'
import { Button } from './Button'
import { cn } from './cn'

export function Skeleton({ className }: { className?: string }) {
  return <div aria-hidden className={cn('animate-pulse rounded-[8px] bg-paper-deep/70', className)} />
}

export function SkeletonRows({ rows = 4, label = 'A carregar…' }: { rows?: number; label?: string }) {
  return (
    <div role="status" aria-label={label} className="flex flex-col gap-3 py-2">
      {Array.from({ length: rows }, (_, i) => (
        <div key={i} className="flex items-center gap-4">
          <Skeleton className="h-4 w-1/3" />
          <Skeleton className="h-4 w-1/6" />
          <Skeleton className="h-4 w-1/5" />
          <Skeleton className="ml-auto h-6 w-14 rounded-full" />
        </div>
      ))}
    </div>
  )
}

export function EmptyState({ icon, title, children, action, className, headingLevel = 3 }: { icon?: ReactNode; title: string; children?: ReactNode; action?: ReactNode; className?: string; headingLevel?: 1 | 2 | 3 }) {
  // Level 1 when the empty state is the whole page (e.g. "not found"), so the page still has an h1.
  const Heading = (['h1', 'h2', 'h3'] as const)[headingLevel - 1]
  return (
    <div className={cn('flex flex-col items-center gap-3 rounded-[16px] border border-dashed border-line px-6 py-12 text-center', className)}>
      {icon && <div className="grid size-11 place-items-center rounded-full bg-paper-soft text-ink-soft">{icon}</div>}
      <Heading className="text-[1.0625rem] font-bold">{title}</Heading>
      {children && <div className="max-w-[440px] text-[0.875rem] text-ink-soft">{children}</div>}
      {action && <div className="mt-1">{action}</div>}
    </div>
  )
}

/**
 * A page or section that could not load. Says why in plain words with the same messages as everywhere else
 * (`errorMessage`, alinha#219): the server's own detail when it sent one, "no access" for a 403, how long to wait for
 * a 429. Only an unexpected error (a bug, not an HTTP answer) shows its technical detail, folded.
 */
export function ErrorState({ error, onRetry }: { error: unknown; onRetry?: () => void }) {
  const status = error instanceof ApiError ? error.status : undefined
  const forbidden = status === 403
  const canRetry = onRetry && !forbidden
  const detail = !(error instanceof ApiError) && !(error instanceof NetworkError) && error instanceof Error ? error.message : null
  return (
    <EmptyState icon={<CloudOff className="size-5" aria-hidden />}
      title={forbidden ? 'Não tem acesso a esta página' : 'Não conseguimos carregar estes dados'}
      action={canRetry && <Button variant="secondary" size="sm" onClick={onRetry}>Tentar de novo</Button>}>
      <div role="alert" className="flex flex-col gap-2">
        <p>{forbidden ? 'Se precisa de a ver, peça acesso a quem gere a sua organização.' : errorMessage(error)}</p>
        {detail && (
          <details className="text-[0.75rem] text-muted">
            <summary className="cursor-pointer">Detalhe técnico</summary>
            <p className="mt-1">{detail}</p>
          </details>
        )}
      </div>
    </EmptyState>
  )
}
