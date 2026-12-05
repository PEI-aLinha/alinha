import type { ReactNode } from 'react'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { ErrorDescriberProvider, ToastProvider } from '@alinha/ui'
import { AppearanceProvider } from './appearance/AppearanceProvider'
import { describeError } from './errors/describeError'

/**
 * App-wide providers, shared by main.tsx and the tests: theme and colour vision, session queries, what `ErrorState`
 * says about an error, and the toasts plugins show with useToast().
 */
export function AppProviders({ queryClient, children }: { queryClient: QueryClient; children: ReactNode }) {
  return (
    <AppearanceProvider>
      <QueryClientProvider client={queryClient}>
        <ErrorDescriberProvider describe={describeError}>
          <ToastProvider>{children}</ToastProvider>
        </ErrorDescriberProvider>
      </QueryClientProvider>
    </AppearanceProvider>
  )
}
