import { useLayoutEffect, useRef, useState } from 'react'
import type { Lineage, LineageNode } from '../api/types'
import { CONFIDENCE_TEXT, METHOD_TEXT } from '../ui/text'
import { Time } from '../ui/ui'
import { LinkDetails, NodeDetails } from './details'
import { layout, type Placed } from './layout'
import './lineage.css'

// Sizes in pixels. The boxes are HTML and the lines are SVG, so both are placed with these numbers.
const BOX = { width: 208, height: 126 }
const GAP = { x: 188, y: 32 }
const MARGIN = 20
const LABEL = { width: 126, right: 24 } // the button on a line, and its distance from the box after it

const left = (item: Placed) => MARGIN + item.column * (BOX.width + GAP.x)
const top = (item: Placed) => MARGIN + item.row * (BOX.height + GAP.y)
const middle = (item: Placed) => top(item) + BOX.height / 2
const labelLeft = (item: Placed) => left(item) - LABEL.right - LABEL.width

/** The path the data took. Selecting a file, prompt or link shows its details below the graph. */
export function LineageView({ lineage }: { lineage: Lineage }) {
  // The key gives another item a fresh start: nothing selected and scrolled to that item.
  return <Graph key={lineage.artifact_id} lineage={lineage} />
}

type Selection = { type: 'node' | 'link'; id: string } // a link is named by its child, which has only one

function Graph({ lineage }: { lineage: Lineage }) {
  const [chosen, setChosen] = useState<Selection>()
  const items = layout(lineage)
  const asked = items.find((item) => item.node.id === lineage.artifact_id) ?? items[0]
  const scrollBox = useScrollTo(asked)
  if (!asked) return null

  // Only the id is kept, so the choice survives polling. If the item is gone, the default returns:
  // the link into the item that was asked about, or that item itself.
  const isShown = ({ type, id }: Selection) => items.some((item) => item.node.id === id && (type === 'node' || item.link))
  const selected = chosen && isShown(chosen) ? chosen : { type: asked.link ? 'link' : 'node', id: asked.node.id } as const
  const selectedItem = items.find((item) => item.node.id === selected.id)!
  const isSelected = (type: Selection['type'], item: Placed) => selected.type === type && selected.id === item.node.id

  const width = Math.max(...items.map(left)) + BOX.width + MARGIN
  const height = Math.max(...items.map(top)) + BOX.height + MARGIN
  // The selected line is drawn last, so that it lies on top where lines share a stretch.
  const linked = items.filter((item) => item.link).sort((a, b) => Number(isSelected('link', a)) - Number(isSelected('link', b)))

  return (
    <div className="lineage">
      <div className="lineage-scroll" ref={scrollBox} role="group" aria-label="Lineage graph">
        <div className="lineage-canvas" style={{ width, height }}>
          <svg width={width} height={height} aria-hidden="true">
            {linked.map((item) => (
              <g key={item.node.id} className={`line ${item.link!.edge.confidence.toLowerCase()}`} data-selected={isSelected('link', item)}>
                <path className="trunk" d={trunkPath(item.link!.parent, item)} />
                <path className="own" d={`M${lineStart(item.link!.parent, item)} ${middle(item)} H${left(item) - 2}`} />
                <path className="arrow" d={`M${left(item) - 9} ${middle(item) - 5} l7 5 l-7 5`} />
              </g>
            ))}
          </svg>
          {items.map((item) => (
            <div key={item.node.id}>
              {item.link && (
                <LinkButton item={item} pressed={isSelected('link', item)} onClick={() => setChosen({ type: 'link', id: item.node.id })} />
              )}
              <NodeButton item={item} isAsked={item === asked} pressed={isSelected('node', item)} onClick={() => setChosen({ type: 'node', id: item.node.id })} />
            </div>
          ))}
        </div>
      </div>
      <section className="lineage-details" aria-label="Details of the selection" aria-live="polite">
        {selected.type === 'link' && selectedItem.link
          ? <LinkDetails edge={selectedItem.link.edge} parent={selectedItem.link.parent.node} child={selectedItem.node} />
          : <NodeDetails node={selectedItem.node} />}
      </section>
    </div>
  )
}

/**
 * Brings the item into view when the graph opens, and again if a new link moves it. If its box and
 * the link into it do not both fit, the link wins, because its explanation is shown first.
 */
function useScrollTo(item: Placed | undefined) {
  const ref = useRef<HTMLDivElement>(null)
  const right = item ? left(item) + BOX.width + MARGIN : 0
  const label = item?.link ? labelLeft(item) - 12 : Infinity
  const bottom = item ? top(item) + BOX.height + MARGIN : 0
  useLayoutEffect(() => {
    const box = ref.current
    if (!box) return
    box.scrollLeft = Math.min(right - box.clientWidth, label)
    box.scrollTop = bottom - box.clientHeight
  }, [right, label, bottom])
  return ref
}

// A line has two parts. The trunk goes down from the parent and is shared with the other children, so
// it is plain. The rest belongs to one child, so its pattern can show the confidence.
const lineStart = (parent: Placed, child: Placed) => left(parent) + BOX.width + (parent.row === child.row ? 0 : 20)

/** Right, down to the child's row, and right again, with rounded corners. Empty on the parent's own row. */
function trunkPath(parent: Placed, child: Placed): string {
  if (parent.row === child.row) return ''
  return `M${left(parent) + BOX.width} ${middle(parent)} h4 q8 0 8 8 V${middle(child) - 8} q0 8 8 8`
}

type ButtonProps = { item: Placed; pressed: boolean; onClick: () => void }

function LinkButton({ item, pressed, onClick }: ButtonProps) {
  const { edge, parent } = item.link!
  return (
    <button type="button" className={`lineage-link ${edge.confidence.toLowerCase()}`} style={{ left: labelLeft(item), top: middle(item), width: LABEL.width }} aria-pressed={pressed} onClick={onClick}
      aria-label={`${METHOD_TEXT[edge.method]}, ${CONFIDENCE_TEXT[edge.confidence]}: ${parent.node.label} to ${item.node.label}`}>
      <span>{METHOD_TEXT[edge.method]}</span>
      <span className="muted">{CONFIDENCE_TEXT[edge.confidence]}</span>
    </button>
  )
}

function NodeButton({ item, isAsked, pressed, onClick }: ButtonProps & { isAsked: boolean }) {
  const { node } = item
  const isPrompt = node.kind === 'PROMPT'
  const [bucket, key] = splitLabel(node)
  // The spaces keep the words apart for a screen reader, which reads the button as one text.
  return (
    <button type="button" className="lineage-node" style={{ left: left(item), top: top(item), ...BOX }}
      aria-pressed={pressed} data-asked={isAsked} onClick={onClick}>
      {isAsked && <span className="lineage-asked">{isPrompt ? 'This prompt' : 'This file'}</span>}{' '}
      <span className="lineage-kind">
        <KindIcon isPrompt={isPrompt} />
        <span>{isPrompt ? 'Through the AI gateway' : `File in ${bucket}`}</span>
      </span>{' '}
      <span className="lineage-key">{key}</span>{' '}
      <span className="lineage-who">{node.person_id}</span>{' '}
      <span className="lineage-who"><Time at={node.created_at} /></span>
    </button>
  )
}

/** "bucket/some/key" becomes the bucket and the key. A bucket name cannot contain a slash. */
function splitLabel({ kind, label }: LineageNode): [bucket: string, key: string] {
  const slash = label.indexOf('/')
  return kind === 'PROMPT' || slash < 0 ? ['', label] : [label.slice(0, slash), label.slice(slash + 1)]
}

const KindIcon = ({ isPrompt }: { isPrompt: boolean }) => (
  <svg width="14" height="14" viewBox="0 0 14 14" fill="none" stroke="currentColor" strokeWidth="1.4" strokeLinejoin="round" aria-hidden="true">
    <path d={isPrompt ? 'M1.5 2h11v7.5H6L3.5 12V9.5h-2z' : 'M3 1h5l3 3v9H3zM8 1v3h3'} />
  </svg>
)
