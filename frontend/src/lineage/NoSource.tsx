import type { ReactNode } from 'react'
import { useEvent } from '../api/processor'

/**
 * Explains why an item has no known source. A copy names its source, so that name is shown even if the
 * source itself is not stored. While pending, the processor has not finished looking. For anything else, the children give the possible reasons.
 */
export function NoSource({ eventId, pending, children }: { eventId: string; pending: boolean; children: ReactNode }) {
  const event = useEvent(eventId).data
  if (pending) return <p className="notice" role="status">Looking for the source…</p>
  if (!event) return null
  const source = event.payload.copy_source
  if (source) {
    return (
      <p className="notice">
        This is a copy of {source.bucket}/{source.key}. That file is not stored here, so where it came from is not known. If its upload is
        reported later, the link appears here by itself.
      </p>
    )
  }
  return (
    <div className="notice">
      <p>{children}</p>
      <p className="muted">A link needs at least 10 matching values that make up at least half of the new content, or identical content.</p>
    </div>
  )
}
