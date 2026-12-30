// What the backend will decide, worked out in the browser BEFORE a step is sent, so that the
// Playground can compare it with what really happened. The outcome itself always comes from the backend.
import type { Decision, LineageEdge, Policy } from '../api/types'

// The same numbers as "lineage" in processor/src/main/resources/application.yaml. They are about personal data.
export const MIN_SHARED = 10
export const MIN_SHARE_OF_NEW = 0.5
// The same numbers as in ParentSelector.java and ContentCoder.java. They are about the content as a whole.
export const PROBABLE = 0.6
export const POSSIBLE = 0.2
const SAME = 0.95
const SAME_SIZE = 0.8
const MIN_SHARED_PIECES = 8
const MIN_PIECES = 50
const MIN_CHARS = 300
const GROUP = 20

type Link = Exclude<LineageEdge['method'], 'DIRECT_COPY'>
export type Prediction = { link: Link | null; confidence?: LineageEdge['confidence']; reason: string }

/** What was predicted when a step was sent. Kept with the step, so later changes cannot alter it. */
export type Expected = { link: Prediction; decision?: Decision }

export type Comparison = {
  shared: number // PANs that are in the original and in the new content
  total: number // all PANs in the new content
}

/** Rounded down, so that 49.9% never reads as "50%, which is too little". */
const percent = (share: number) => `${Math.floor(share * 100)}%`

/** Prompts are compared by their personal data only, because the gateway passes on nothing else. */
export function predictPromptLink({ shared, total }: Comparison): Prediction {
  if (total === 0) return { link: null, reason: 'It has no PANs to compare.' }
  if (shared < MIN_SHARED) {
    return { link: null, reason: `Only ${shared} of its ${total} PANs come from the original. A link needs at least ${MIN_SHARED}.` }
  }
  const share = `${shared} of its ${total} PANs come from the original (${percent(shared / total)}).`
  if (shared / total < MIN_SHARE_OF_NEW) return { link: null, reason: `${share} A link needs at least half.` }
  return { link: 'PII_OVERLAP', confidence: 'PROBABLE', reason: `${share} That is at least ${MIN_SHARED}, and at least half.` }
}

/** The letters and digits in a file with this many rows, "id,pan" first, as written by simulator/values.go. */
const cleanLength = (rows: number) => Array.from({ length: rows }, (_, i) => String(i + 1).length + 10).reduce((a, b) => a + b, 'idpan'.length)

/** How much of the new file is known, and how much of the old one was taken. Undefined if there is too little to compare. */
function compareContent(kept: number, total: number, original: number) {
  if (cleanLength(total) < MIN_CHARS) return undefined
  // The kept rows are the first ones, so they are one unbroken text. Each row is also one pair of values.
  const groups = (rows: number) => Math.max(0, cleanLength(rows) - GROUP + 1)
  const share = (shared: number, pieces: number, ofOriginal: number) => ({
    shared, pieces, ofNew: shared / pieces, ofOld: shared / ofOriginal,
    isSameSize: Math.min(pieces, ofOriginal) >= SAME_SIZE * Math.max(pieces, ofOriginal),
  })
  return [share(groups(kept), groups(total), groups(original)), share(kept, total, original)]
}

/** An edited file that keeps the first rows of the original and gets new ones. The same rules as ParentSelector.java. */
export function predictFileLink(kept: number, added: number, original: number): Prediction {
  if (kept === original && added === 0) {
    return { link: 'SAME_CONTENT', confidence: 'HIGH', reason: 'Nothing was changed, so both files have the same hash.' }
  }
  const total = kept + added
  const compared = compareContent(kept, total, original)
  const enough = compared?.filter(({ shared }) => shared >= MIN_SHARED_PIECES)
  const share = total === 0 ? 'It has no rows.' : `${kept} of its ${total} rows come from the original (${percent(kept / total)}).`
  const isSame = compared?.some(({ ofNew, ofOld, pieces }) => pieces >= MIN_PIECES && ofNew >= SAME && ofOld >= SAME)
  if (isSame && compared?.every(({ isSameSize }) => isSameSize)) {
    return { link: 'SIMILAR_CONTENT', confidence: 'HIGH', reason: `${share} And nearly all of the original is still there.` }
  }
  if (enough?.some(({ ofNew, pieces }) => pieces >= MIN_PIECES && ofNew >= PROBABLE)) {
    return { link: 'SIMILAR_CONTENT', confidence: 'PROBABLE', reason: `${share} That is at least ${percent(PROBABLE)}.` }
  }
  if (enough?.some(({ ofOld }) => ofOld >= SAME)) {
    return { link: 'SIMILAR_CONTENT', confidence: 'PROBABLE', reason: `${share} But the new file contains nearly all of the original.` }
  }
  const personalData = predictPromptLink({ shared: kept, total })
  if (personalData.link) return { ...personalData, reason: `${share} For the text that is not enough, but at least half of its PANs are known.` }
  if (enough?.some(({ ofNew, ofOld }) => ofNew >= POSSIBLE || ofOld >= PROBABLE)) {
    return { link: 'SIMILAR_CONTENT', confidence: 'POSSIBLE', reason: `${share} That is at least ${percent(POSSIBLE)}, but too little to be sure.` }
  }
  return { link: null, reason: compared ? `${share} A link needs at least ${percent(POSSIBLE)}.` : `${share} The file is too short to compare its text, and ${lowerFirst(personalData.reason)}` }
}

const lowerFirst = (text: string) => text.charAt(0).toLowerCase() + text.slice(1)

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
