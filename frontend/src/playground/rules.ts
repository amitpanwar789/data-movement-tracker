// What the backend will decide, worked out in the browser BEFORE a step is sent, so that the
// Playground can compare it with what really happened. The outcome itself always comes from the backend.
import type { Decision, LineageEdge, Policy } from '../api/types'

// The same numbers as "lineage" in processor/src/main/resources/application.yaml.
export const MIN_SHARED = 10
export const MIN_SHARE_OF_NEW = 0.5

export type Comparison = {
  shared: number // PANs that are in the original and in the new content
  total: number // all PANs in the new content
  unchanged?: boolean // byte for byte the same file
}
export type Prediction = { link: Exclude<LineageEdge['method'], 'DIRECT_COPY'> | null; reason: string }

/** What was predicted when a step was sent. Kept with the step, so later changes cannot alter it. */
export type Expected = { link: Prediction; decision?: Decision }

/** The same rule as ParentSelector.java in the processor. */
export function predictLink({ shared, total, unchanged = false }: Comparison): Prediction {
  if (unchanged) return { link: 'SAME_CONTENT', reason: 'Nothing was changed, so both files have the same hash.' }
  if (total === 0) return { link: null, reason: 'It has no PANs to compare.' }
  if (shared < MIN_SHARED) {
    return { link: null, reason: `Only ${shared} of its ${total} PANs come from the original. A link needs at least ${MIN_SHARED}.` }
  }
  // Rounded down, so that 49.9% never reads as "50%, which is too little".
  const share = `${shared} of its ${total} PANs come from the original (${Math.floor((shared / total) * 100)}%).`
  if (shared / total < MIN_SHARE_OF_NEW) return { link: null, reason: `${share} A link needs at least half.` }
  return { link: 'PII_OVERLAP', reason: `${share} That is at least ${MIN_SHARED}, and at least half.` }
}

const STRENGTH: Record<Decision, number> = { ALLOW: 0, ALERT: 1, REDACT: 2, BLOCK: 3 }

/** The same rule as decide() in ai-gateway/policy.go: the strongest match wins, then the first. None: allowed. */
export function matchingPolicy(policies: Policy[], pans: number): Policy | undefined {
  return policies
    .filter((policy) => policy.source === 'ai_gateway' && policy.data_types.includes('IN_PAN') && pans >= policy.min_count)
    .sort((a, b) => STRENGTH[b.action] - STRENGTH[a.action])[0]
}

/** Different PANs in a text, in capitals. The same pattern as the gateway (ai-gateway/detect.go). */
export function findPans(text: string): string[] {
  return [...new Set(text.toUpperCase().match(/\b[A-Z]{3}[ABCFGHJLPT][A-Z]\d{4}[A-Z]\b/g))]
}

export function comparePrompt(text: string, original: string[]): Comparison {
  const pans = findPans(text)
  return { total: pans.length, shared: pans.filter((pan) => original.includes(pan)).length }
}
