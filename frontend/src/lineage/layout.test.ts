import { expect, test } from 'vitest'
import type { Lineage } from '../api/types'
import { layout } from './layout'

/** graph('a b c', 'a>b b>c') has three items and two links. */
function graph(ids: string, links = ''): Lineage {
  const nodes = ids.split(' ').map((id) => ({ id, kind: 'S3_OBJECT' as const, label: id, person_id: 'yash', created_at: '2027-01-04T10:00:00Z' }))
  const edges = links.split(' ').filter(Boolean).map((link) => {
    const [parent_id, child_id] = link.split('>') as [string, string]
    return { parent_id, child_id, method: 'DIRECT_COPY' as const, confidence: 'CERTAIN' as const, evidence: {} }
  })
  return { pending: false, artifact_id: nodes[0]!.id, nodes, edges }
}

/** { a: [column, row] } */
const cells = (lineage: Lineage) => Object.fromEntries(layout(lineage).map(({ node, column, row }) => [node.id, [column, row]]))

test('a chain is one straight row', () => {
  expect(cells(graph('a b c', 'a>b b>c'))).toEqual({ a: [0, 0], b: [1, 0], c: [2, 0] })
})

test('branches never share a cell, however deep the first one goes', () => {
  // a has children b, e and f; b has children c and d.
  expect(cells(graph('a b c d e f', 'a>b a>e a>f b>c b>d'))).toEqual({ a: [0, 0], b: [1, 0], c: [2, 0], d: [2, 1], e: [1, 2], f: [1, 3] })
})

test('each item knows the link into it and its parent', () => {
  const [a, b] = layout(graph('a b', 'a>b'))
  expect(a!.link).toBeUndefined()
  expect(b!.link).toMatchObject({ edge: { parent_id: 'a', child_id: 'b' } })
  expect(b!.link!.parent).toBe(a)
})

test('a chain of 21, the longest path in one direction, uses 21 columns', () => {
  const ids = Array.from({ length: 21 }, (_, i) => `n${i}`)
  const links = ids.slice(1).map((id, i) => `${ids[i]}>${id}`)
  const placed = layout(graph(ids.join(' '), links.join(' ')))
  expect(placed.map((item) => item.column)).toEqual(ids.map((_, i) => i))
  expect(placed.every((item) => item.row === 0)).toBe(true)
})

test('an item without links gets its own row, and a link to a missing item is not drawn', () => {
  const placed = layout(graph('a b lonely', 'a>b gone>lonely b>gone'))
  expect(placed.map(({ column, row }) => [column, row])).toEqual([[0, 0], [1, 0], [0, 1]])
  expect(placed[2]!.link).toBeUndefined()
})

test('a cycle ends and still shows every item once', () => {
  expect(cells(graph('a b c', 'a>b b>c c>a'))).toEqual({ a: [0, 0], b: [1, 0], c: [2, 0] })
  expect(cells(graph('a', 'a>a'))).toEqual({ a: [0, 0] })
})
