import { screen, within } from '@testing-library/react'
import { beforeEach, expect, test } from 'vitest'
import type { Lineage } from '../api/types'
import { copyAlertDetail, copyLineage, customers, customersLineage, policies, prompt, promptAlertDetail, promptEvent, promptLineage, publicCopy } from '../test/data'
import { openApp } from '../test/render'
import { onGet } from '../test/server'

const AFTER_A_POLL = { timeout: 4000 }

/** The lineage the backend answers with. The alert screen shows it with LineageView. */
let lineage: Lineage
let alertCalls: URL[]
const details = () => within(screen.getByRole('region', { name: 'Details of the selection' }))
const node = (name: RegExp) => screen.findByRole('button', { name })

function openGraph(shown: Lineage) {
  lineage = shown
  alertCalls = onGet('/api/alerts/:id', () => ({ ...(shown.artifact_id === prompt.id ? promptAlertDetail : copyAlertDetail), lineage }))
  return openApp('/alerts/some-id').user
}

beforeEach(() => {
  onGet('/api/policies', policies)
  onGet('/api/events/:id', promptEvent)
  onGet('/api/artifacts/:id', (url) => [customers, publicCopy, prompt].find(({ id }) => url.pathname.endsWith(id))!)
})

test('starts with the link into the item that was asked about, and explains it', async () => {
  openGraph(promptLineage)
  const link = await screen.findByRole('button', { name: 'Matching values, Probable: prod-data/customers.csv to AI prompt' })
  expect(link).toHaveAttribute('aria-pressed', 'true')
  expect(details().getByText(/Yash downloaded/)).toHaveTextContent(
    /^Yash downloaded prod-data\/customers\.csv on .+, before sending the prompt\. 38 of the 40 sensitive values in the prompt \(95%\) are also in the downloaded file\.$/,
  )
  expect(details().getByText('Probable confidence.')).toBeVisible()
})

test('explains a copy and an unchanged re-upload', async () => {
  const user = openGraph(copyLineage)
  await screen.findByRole('button', { name: /^Copied in S3, Certain/ })
  expect(details().getByText(/^Rahul copied/)).toHaveTextContent('Rahul copied prod-data/customers.csv to public-site/data.csv. The S3 copy event names the source file.')

  const edge = copyLineage.edges[0]!
  lineage = { ...copyLineage, edges: [{ ...edge, method: 'SAME_CONTENT', confidence: 'HIGH', evidence: { read_event_id: 's3:read', read_at: customers.created_at } }] }
  await user.click(await screen.findByRole('button', { name: /^Same content, High/ }, AFTER_A_POLL))
  expect(details().getByText(/^Rahul downloaded/)).toHaveTextContent(/before uploading public-site\/data\.csv\. Both have exactly the same content\.$/)
})

test('selects a file with the mouse and with the keyboard', async () => {
  const user = openGraph(promptLineage)
  const file = await node(/customers\.csv xena/)
  await user.click(file)
  expect(file).toHaveAttribute('aria-pressed', 'true')
  expect(screen.getAllByRole('button', { pressed: true })).toHaveLength(1)
  expect(await details().findByText('500 PANs')).toBeVisible()
  expect(details().getByText('prod-data, private')).toBeVisible()
  expect(details().getByText('Scanned')).toBeVisible()
  expect(details().getByRole('link', { name: "Open this file's page" })).toHaveAttribute('href', `/files/${customers.id}`)

  await user.tab() // to the link
  await user.tab() // to the prompt
  await user.keyboard('{Enter}')
  expect(await node(/^This prompt/)).toHaveAttribute('aria-pressed', 'true')
  expect(await details().findByText('40 PANs')).toBeVisible()
  await user.tab({ shift: true })
  await user.keyboard(' ')
  expect(details().getByText(/Yash downloaded/)).toBeVisible()
})

test('says when a file was deleted or could not be scanned', async () => {
  onGet('/api/artifacts/:id', { ...customers, scan_status: 'FAILED', findings: [], deleted_at: prompt.created_at })
  const user = openGraph(promptLineage)
  await user.click(await node(/customers\.csv xena/))
  expect(await details().findByText(/Not known, because its text is not known/)).toBeVisible()
  expect(details().queryByText('Nothing sensitive')).not.toBeInTheDocument()
  expect(details().queryByText('No')).not.toBeInTheDocument()
})

test('the selection survives a poll, and falls back when the item disappears', async () => {
  const user = openGraph({ ...customersLineage, artifact_id: publicCopy.id })
  await user.click(await node(/^Through the AI gateway/))
  const calls = alertCalls.length
  // A changed answer, so that the screen really draws again.
  lineage = { ...lineage, nodes: lineage.nodes.map((item) => ({ ...item, person_id: 'changed' })) }
  expect(await screen.findByRole('button', { name: /customers\.csv changed/ }, AFTER_A_POLL)).toBeVisible()
  expect(alertCalls.length).toBeGreaterThan(calls)
  expect(await node(/^Through the AI gateway/)).toHaveAttribute('aria-pressed', 'true')

  lineage = copyLineage
  expect(await screen.findByRole('button', { name: /^Copied in S3/, pressed: true }, AFTER_A_POLL)).toBeVisible()
  expect(screen.queryByRole('button', { name: /AI gateway/ })).not.toBeInTheDocument()
})

test('an item without links is selected itself', async () => {
  openGraph({ ...promptLineage, nodes: [promptLineage.nodes[1]!], edges: [] })
  expect(await node(/^This prompt/)).toHaveAttribute('aria-pressed', 'true')
  expect(await details().findByText('40 PANs')).toBeVisible()
})
