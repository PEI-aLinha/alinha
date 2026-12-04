import { createContext, type ReactNode } from 'react'

/** What `ErrorState` shows for an error. */
export interface ErrorDescription {
  title: string
  message: string
  /** The person is not allowed to see this: shown with a lock instead of the "could not load" icon. */
  isRefusal?: boolean
  /** Whether asking again can work: without it, the page's retry is not offered. */
  canRetry: boolean
  /** What to do instead of, or besides, retrying (e.g. reload the page). */
  action?: { label: string; run: () => void }
  /** For bugs only: shown folded under "Detalhe técnico". */
  technicalDetail?: string
}

export type DescribeError = (error: unknown) => ErrorDescription

/** Used where nothing says more about the error (a component on its own, as in a plugin's tests). */
const describeUnknownError: DescribeError = () => ({
  title: 'Não conseguimos carregar estes dados',
  message: 'Tente de novo dentro de instantes.',
  canRetry: true,
})

export const ErrorDescriberContext = createContext<DescribeError>(describeUnknownError)

/** Mounted once by the shell, which knows the host's errors: the design system itself knows nothing about HTTP. */
export function ErrorDescriberProvider({ describe, children }: { describe: DescribeError; children: ReactNode }) {
  return <ErrorDescriberContext.Provider value={describe}>{children}</ErrorDescriberContext.Provider>
}
