import { expect, test } from 'vitest'
import type { Policy } from '../api/types'
import { policies } from '../test/data'
import { comparePrompt, findPans, matchingPolicy, predictLink } from './rules'

test.each([
  { shared: 9, total: 9, link: null }, // one value too few, although all of them match
  { shared: 10, total: 10, link: 'PII_OVERLAP' },
  { shared: 10, total: 20, link: 'PII_OVERLAP' }, // exactly half
  { shared: 10, total: 21, link: null }, // just under half
  { shared: 499, total: 999, link: null },
  { shared: 0, total: 0, link: null },
  { shared: 0, total: 50, link: null },
  { shared: 100, total: 100, unchanged: true, link: 'SAME_CONTENT' },
  { shared: 0, total: 0, unchanged: true, link: 'SAME_CONTENT' }, // the hash decides, even without any values
])('$shared shared of $total, unchanged $unchanged: $link', ({ link, ...comparison }) => {
  expect(predictLink(comparison).link).toBe(link)
})

test('the reason names the condition that decided', () => {
  expect(predictLink({ shared: 9, total: 9 }).reason).toContain('Only 9 of its 9 PANs')
  expect(predictLink({ shared: 499, total: 999 }).reason).toContain('(49%). A link needs at least half')
  expect(predictLink({ shared: 0, total: 0 }).reason).toContain('no PANs')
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
