import { useCallback, useMemo } from 'react'
import { useQuery } from '@tanstack/react-query'
// useHost lives in index.ts (the contract with the shell); it is only used when the hook runs, so the circular
// import is safe.
import { useHost } from './index'

/** `person`: a name; `system`: "Sistema"; `removed`: "Utilizador removido" (deleted, or not in this organization). */
export type UserNameKind = 'person' | 'system' | 'removed'

/** A person's name as `POST /api/users/names` answers it (`UserName` in the contract). */
export interface UserName {
  name: string
  kind: UserNameKind
}

/** The audit trail's actor for jobs and automatic steps. */
export const SYSTEM_SUBJECT = 'system'
export const SYSTEM_NAME = 'Sistema'
/** What the backend answers for a deleted account, or one outside the organization. */
export const REMOVED_USER_NAME = 'Utilizador removido'
/** Shown while the names load, when they cannot be loaded, or for an empty subject. Never an id. */
export const UNKNOWN_USER_NAME = 'Utilizador'
/** Most subjects the backend takes per call; longer lists are split. */
export const MAX_SUBJECTS_PER_CALL = 100

/** Names are cached by the backend for a minute too: asking again sooner would not change them. */
const STALE_TIME_MS = 60_000

interface UserNamesResponse {
  names: Record<string, UserName>
}

export interface UseUserNames {
  /** The name to show for [subject]: never its id (see [UNKNOWN_USER_NAME]). */
  nameOf: (subject: string | null | undefined) => string
  /** Subject → name, for the subjects already resolved. */
  names: Readonly<Record<string, UserName>>
  isLoading: boolean
  /** Names could not be loaded (e.g. 503 `IDENTITY_UNAVAILABLE`); `nameOf` still answers a label. */
  isError: boolean
  error: Error | null
}

function chunks<T>(items: readonly T[], size: number): T[][] {
  return Array.from({ length: Math.ceil(items.length / size) }, (_, i) => items.slice(i * size, (i + 1) * size))
}

/**
 * People's names for the Keycloak `sub`s a page shows (audit actors, owners, assignees, consultants), through
 * `POST /api/users/names` (#204). Pass every subject of the page at once: they are deduplicated and sent in as few
 * calls as possible, and cached per organization.
 *
 * Render `nameOf(subject)`, never the subject: `system` is "Sistema", a deleted account or anyone outside the
 * organization is "Utilizador removido", and while loading or when the identity provider is down it is "Utilizador".
 *
 * ```tsx
 * const { nameOf } = useUserNames(events.map((event) => event.actor))
 * return <td>{nameOf(event.actor)}</td>
 * ```
 */
export function useUserNames(subjects: readonly (string | null | undefined)[]): UseUserNames {
  const { api } = useHost()
  const key = [...new Set(subjects.filter((s): s is string => !!s && s !== SYSTEM_SUBJECT))].sort((a, b) => a.localeCompare(b)).join('\n')
  const people = useMemo(() => (key ? key.split('\n') : []), [key])

  const query = useQuery<Record<string, UserName>, Error>({
    queryKey: ['core', 'user-names', ...people],
    enabled: people.length > 0,
    staleTime: STALE_TIME_MS,
    queryFn: async ({ signal }) => {
      const answers = await Promise.all(
        chunks(people, MAX_SUBJECTS_PER_CALL).map((batch) =>
          api<UserNamesResponse>('/users/names', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ subjects: batch }),
            signal,
          }),
        ),
      )
      return Object.assign({}, ...answers.map((answer) => answer.names)) as Record<string, UserName>
    },
  })

  const names = useMemo(() => query.data ?? {}, [query.data])
  const nameOf = useCallback(
    (subject: string | null | undefined) => {
      if (subject === SYSTEM_SUBJECT) return SYSTEM_NAME
      return (subject && names[subject]?.name) || UNKNOWN_USER_NAME
    },
    [names],
  )

  return { nameOf, names, isLoading: query.isLoading, isError: query.isError, error: query.error }
}
