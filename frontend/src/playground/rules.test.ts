import { expect, test } from 'vitest'
import type { Policy } from '../api/types'
import { policies } from '../test/data'
import { comparePrompt, findPans, matchingPolicy, predictFileLink, predictPromptLink } from './rules'

test.each([
  { shared: 9, total: 9, link: null }, // one value too few, although all of them match
  { shared: 10, total: 10, link: 'PII_OVERLAP' },
  { shared: 10, total: 20, link: 'PII_OVERLAP' }, // exactly half
  { shared: 10, total: 21, link: null }, // just under half
  { shared: 499, total: 999, link: null },
  { shared: 0, total: 0, link: null },
  { shared: 0, total: 50, link: null },
])('prompt: $shared shared of $total: $link', ({ link, ...comparison }) => {
  expect(predictPromptLink(comparison).link).toBe(link)
})

// Checked against the real processor in e2e/test_e2e.py.
test.each([
  [100, 0, 'SAME_CONTENT', 'HIGH'],
  [0, 0, null],
  [97, 0, 'SIMILAR_CONTENT', 'HIGH'], // nearly nothing changed
  [97, 5, 'SIMILAR_CONTENT', 'HIGH'],
  [97, 6, 'SIMILAR_CONTENT', 'PROBABLE'],
  [60, 20, 'SIMILAR_CONTENT', 'PROBABLE'],
  [60, 39, 'SIMILAR_CONTENT', 'PROBABLE'],
  [60, 50, 'PII_OVERLAP', 'PROBABLE'], // 54%: too little text, but enough PANs
  [40, 60, 'SIMILAR_CONTENT', 'POSSIBLE'],
  [40, 170, null], // 19%
  [100, 200, 'SIMILAR_CONTENT', 'PROBABLE'], // all of the original is in it
  [70, 200, 'SIMILAR_CONTENT', 'POSSIBLE'],
  [9, 0, null], // too short to compare, and too few PANs
  [12, 2, 'PII_OVERLAP', 'PROBABLE'], // too short to compare, but enough PANs
  [30, 0, 'SIMILAR_CONTENT', 'PROBABLE'],
])('file: %i rows kept and %i added: %s %s', (kept, added, link, confidence?) => {
  expect(predictFileLink(kept, added, 100)).toMatchObject({ link, ...(confidence && { confidence }) })
})

test('the reason names the condition that decided', () => {
  expect(predictPromptLink({ shared: 9, total: 9 }).reason).toContain('Only 9 of its 9 PANs')
  expect(predictPromptLink({ shared: 499, total: 999 }).reason).toContain('(49%). A link needs at least half')
  expect(predictPromptLink({ shared: 0, total: 0 }).reason).toContain('no PANs')
  expect(predictFileLink(60, 50, 100).reason).toContain('60 of its 110 rows come from the original (54%). For the text')
  expect(predictFileLink(9, 0, 100).reason).toContain('The file is too short to compare its text, and only 9 of its 9 PANs')
})

test('finds PANs the way the gateway does', () => {
  expect(findPans('abcpe1234f, ABCPE1234F and ABCPE1235F.')).toEqual(['ABCPE1234F', 'ABCPE1235F'])
  expect(findPans('ABCDE1234F xABCPE1234F nothing')).toEqual([]) // D is not a holder type; no word boundary
  expect(comparePrompt('ABCPE1234F ABCPE9999F', ['ABCPE1234F'])).toEqual({ shared: 1, total: 2 })
})

test('the strongest matching prompt policy wins, then the first one', () => {
  const [block, s3Only] = policies as [Policy, Policy]
  expect(matchingPolicy(policies, 4)).toBeUndefined()
  expect(matchingPolicy(policies, 5)).toBe(block)
  const alert: Policy = { ...block, id: 'alert', action: 'ALERT', min_count: 1 }
  const redact: Policy = { ...block, id: 'redact', action: 'REDACT', min_count: 3 }
  const all = [alert, s3Only, redact, { ...redact, id: 'second' }, block]
  expect([1, 3, 5].map((pans) => matchingPolicy(all, pans)?.id)).toEqual(['alert', 'redact', 'pan-in-prompt'])
  expect(matchingPolicy([{ ...block, data_types: ['CARD'] }], 50)).toBeUndefined()
})
