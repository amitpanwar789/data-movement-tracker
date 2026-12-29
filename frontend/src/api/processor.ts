// Hooks for the processor API. Every one polls, so the screens follow the backend without a reload.
import { keepPreviousData, useQuery } from '@tanstack/react-query'
import { HttpError, request, withQuery } from './http'
import type { Action, Alert, AlertDetail, Artifact, Lineage, Policy, Severity, TrackedEvent, TrackedFile } from './types'

export const POLL_MS = 2000
export const LIST_LIMIT = 200

export type AlertFilters = { severity?: Severity; person?: string; event_id?: string }
export type EventFilters = { person?: string; action?: Action }
export type FileFilters = { q?: string; sensitive?: boolean }

function useList<T>(path: string) {
  // The old rows stay on screen while a new filter loads.
  return useQuery({ queryKey: [path], queryFn: () => request<T[]>(path), refetchInterval: POLL_MS, placeholderData: keepPreviousData })
}

/** Without an id nothing is requested. */
function useOne<T>(path: string | undefined, interval: (data?: T) => number = () => POLL_MS) {
  return useQuery({
    queryKey: [path],
    queryFn: () => request<T>(path!),
    enabled: path !== undefined,
    refetchInterval: (query) => interval(query.state.data as T | undefined),
  })
}

const byId = (path: string, id: string | undefined, suffix = '') =>
  id === undefined ? undefined : `${path}/${encodeURIComponent(id)}${suffix}`

export const useAlerts = (filters: AlertFilters = {}) => useList<Alert>(withQuery('/api/alerts', { limit: LIST_LIMIT, ...filters }))
export const useEvents = (filters: EventFilters = {}) => useList<TrackedEvent>(withQuery('/api/events', { limit: LIST_LIMIT, ...filters }))
export const useFiles = (filters: FileFilters = {}) => useList<TrackedFile>(withQuery('/api/files', { limit: LIST_LIMIT, ...filters }))
export const usePeople = () => useList<string>('/api/people')
export const usePolicies = () => useList<Policy>('/api/policies')

export const useAlert = (id?: string) => useOne<AlertDetail>(byId('/api/alerts', id))
export const useArtifact = (id?: string) => useOne<Artifact>(byId('/api/artifacts', id))
/** Asks more often while the processor is still adding links. */
export const useLineage = (id?: string) => useOne<Lineage>(byId('/api/artifacts', id, '/lineage'), (lineage) => (lineage?.pending ? 500 : POLL_MS))
export const useEvent = (id?: string) => useOne<TrackedEvent>(byId('/api/events', id))

/** Returns null while the processor has not stored the event yet. */
export async function fetchEvent(id: string): Promise<TrackedEvent | null> {
  try {
    return await request<TrackedEvent>(byId('/api/events', id)!)
  } catch (error) {
    if (error instanceof HttpError && error.status === 404) return null
    throw error
  }
}
