// Decides which box goes in which column and row. It knows nothing about pixels or React.
import type { Lineage, LineageEdge, LineageNode } from '../api/types'

export type Placed = {
  node: LineageNode
  column: number
  row: number
  /** The link into this item. It is stored here because an item has at most one parent. */
  link?: { edge: LineageEdge; parent: Placed }
}

/**
 * Every step of the data is one column to the right. A first child stays on its parent's row, so a
 * simple path is a straight line, and each further child starts a new row below.
 */
export function layout({ nodes, edges }: Lineage): Placed[] {
  const nodeById = new Map(nodes.map((node) => [node.id, node]))
  const parentEdge = new Map<string, LineageEdge>()
  const childEdges = new Map<string, LineageEdge[]>()
  for (const edge of edges) {
    // A link to an item that was not sent cannot be drawn.
    if (!nodeById.has(edge.parent_id) || !nodeById.has(edge.child_id) || parentEdge.has(edge.child_id)) continue
    parentEdge.set(edge.child_id, edge)
    childEdges.set(edge.parent_id, [...(childEdges.get(edge.parent_id) ?? []), edge])
  }

  const placed = new Map<string, Placed>()
  let rows = 0

  function place(node: LineageNode, column: number, row: number, link?: Placed['link']) {
    const parent: Placed = { node, column, row, link }
    placed.set(node.id, parent)
    rows = Math.max(rows, row + 1)
    let isFirst = true
    for (const edge of childEdges.get(node.id) ?? []) {
      if (placed.has(edge.child_id)) continue // only in a cycle, which would otherwise never end
      place(nodeById.get(edge.child_id)!, column + 1, isFirst ? row : rows, { edge, parent })
      isFirst = false
    }
  }

  for (const node of nodes) if (!parentEdge.has(node.id)) place(node, 0, rows)
  // Whatever is left belongs to a cycle, so it has no first item. Start anywhere.
  for (const node of nodes) if (!placed.has(node.id)) place(node, 0, rows)

  return nodes.map((node) => placed.get(node.id)!)
}
