import { useContext, type ReactNode } from 'react'
import { CloudOff, Lock, SearchX } from 'lucide-react'
import { Button } from './Button'
import { cn } from './cn'
import { ErrorDescriberContext } from './ErrorDescriber'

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
      {children && <div className="max-w-[440px] text-[0.9375rem] text-ink-soft">{children}</div>}
      {action && <div className="mt-1">{action}</div>}
    </div>
  )
}

/** A page or record that does not exist: retrying cannot help, so offer a way out (`action`, e.g. a link home). */
export function NotFoundState({ headingLevel = 2, children, action }: { headingLevel?: 1 | 2 | 3; children?: ReactNode; action?: ReactNode }) {
  return (
    <EmptyState headingLevel={headingLevel} icon={<SearchX className="size-5" aria-hidden />} title="Não encontrámos esta página" action={action}>
      {children ?? 'O endereço pode estar incompleto, ou o que procurava foi removido.'}
    </EmptyState>
  )
}

/**
 * A page or section that could not load. What it says, and whether a retry can help, comes from the
 * `ErrorDescriberProvider` around it (the shell's), so pages only pass the error.
 */
export function ErrorState({ error, onRetry }: { error: unknown; onRetry?: () => void }) {
  const { title, message, isRefusal, canRetry, action, technicalDetail } = useContext(ErrorDescriberContext)(error)
  const retry = canRetry ? onRetry : undefined
  const Icon = isRefusal ? Lock : CloudOff
  return (
    <EmptyState icon={<Icon className="size-5" aria-hidden />} title={title}
      action={(action || retry) && (
        <div className="flex flex-wrap justify-center gap-2">
          {action && <Button variant="secondary" size="sm" onClick={action.run}>{action.label}</Button>}
          {retry && <Button variant="secondary" size="sm" onClick={retry}>Tentar de novo</Button>}
        </div>
      )}>
      <div role="alert" className="flex flex-col gap-2">
        <p>{message}</p>
        {technicalDetail && (
          <details className="text-[0.75rem] text-muted">
            <summary className="cursor-pointer">Detalhe técnico</summary>
            <p className="mt-1">{technicalDetail}</p>
          </details>
        )}
      </div>
    </EmptyState>
  )
}
