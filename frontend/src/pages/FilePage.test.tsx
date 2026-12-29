import { screen, waitFor, within } from '@testing-library/react'
import { beforeEach, expect, test, vi } from 'vitest'
import type { Artifact, Lineage } from '../api/types'
import { copyLineage, customers, prompt, promptLineage, uploadEvent } from '../test/data'
import { openApp } from '../test/render'
import { onGet } from '../test/server'

// LineageView has its own tests. Here it only matters that it gets the right lineage.
vi.mock('../lineage/LineageView', () => ({
  LineageView: ({ lineage }: { lineage: Lineage }) => <ul aria-label="Lineage">{lineage.nodes.map((node) => <li key={node.id}>{node.label}</li>)}</ul>,
}))

const AFTER_A_POLL = { timeout: 4000 } // the screen asks again every 2 seconds
const older: Artifact = { ...customers, id: '00000000-0000-4000-8000-000000000009', created_at: '2027-01-03T09:00:00Z', version_id: 'v0', person_id: 'rahul', findings: [] }
const noLinks: Lineage = { artifact_id: customers.id, pending: false, nodes: [], edges: [] }

beforeEach(() => void onGet('/api/events/:id', uploadEvent))

test('shows the facts, the versions and the lineage of a file', async () => {
  onGet('/api/artifacts/:id', customers)
  const versionCalls = onGet('/api/artifacts', [customers, older])
  onGet('/api/artifacts/:id/lineage', copyLineage)
  openApp(`/files/${customers.id}`)

  expect(await screen.findByRole('heading', { name: 'customers.csv' })).toBeVisible()
  for (const text of ['500 PANs', 'Scanned', 'v1', 's3:up', 'Private']) expect(screen.getAllByText(text)[0]).toBeVisible()

  const list = within((await screen.findByText(/\(newest\)/)).closest('ol')!)
  const [newest, oldest] = list.getAllByRole('listitem')
  expect(newest).toHaveAttribute('aria-current', 'true')
  expect(newest).toHaveTextContent('(shown here)')
  expect(oldest).toHaveTextContent('rahul')
  expect(within(oldest!).getByRole('link')).toHaveAttribute('href', `/files/${older.id}`)
  expect(versionCalls[0]!.search).toBe('?bucket=prod-data&key=customers.csv')

  expect(within(await screen.findByRole('list', { name: 'Lineage' })).getAllByRole('listitem').map((item) => item.textContent))
    .toEqual(['prod-data/customers.csv', 'public-site/data.csv'])
})

test('opening an older version shows that version', async () => {
  onGet('/api/artifacts/:id', (url) => (url.pathname.endsWith(older.id) ? older : customers))
  onGet('/api/artifacts', [customers, older])
  onGet('/api/artifacts/:id/lineage', noLinks)
  const { user } = openApp(`/files/${customers.id}`)
  const list = (await screen.findByText(/\(newest\)/)).closest('ol')!
  await user.click(within(list).getByRole('link'))
  expect(await screen.findByText('v0')).toBeVisible()
  expect(screen.getAllByText('Nothing sensitive')[0]).toBeVisible()
})

test('says when there are no links and only one version, then shows a link that arrives late', async () => {
  let lineage = noLinks
  onGet('/api/artifacts/:id', { ...customers, deleted_at: '2027-01-04T11:00:00Z' })
  onGet('/api/artifacts', [customers])
  onGet('/api/artifacts/:id/lineage', () => lineage)
  openApp(`/files/${customers.id}`)
  expect(await screen.findByText(/No links found/)).toBeVisible()
  expect(screen.getByText('This is the only version.')).toBeVisible()
  expect(screen.getByText('Deleted')).toBeVisible()
  lineage = copyLineage
  expect(await screen.findByRole('list', { name: 'Lineage' }, AFTER_A_POLL)).toBeVisible()
  expect(screen.queryByText(/No links found/)).not.toBeInTheDocument()
})

test('an ID can also be a prompt, which has no versions or scan', async () => {
  onGet('/api/artifacts/:id', prompt)
  onGet('/api/artifacts/:id/lineage', promptLineage)
  openApp(`/files/${prompt.id}`)
  expect(await screen.findByRole('heading', { name: 'AI prompt' })).toBeVisible()
  expect(screen.getByText('40 PANs')).toBeVisible()
  expect(await screen.findByRole('list', { name: 'Lineage' })).toBeVisible()
  expect(screen.queryByText('Versions of this file')).not.toBeInTheDocument()
  expect(screen.queryByText('Scan')).not.toBeInTheDocument()
})

test.each([
  [404, 'File not found'],
  [400, 'This address is not valid'],
])('explains a %i answer', async (status, title) => {
  onGet('/api/artifacts/:id', { status }, status)
  openApp('/files/not-an-id')
  expect(await screen.findByRole('heading', { name: title })).toBeVisible()
  expect(screen.getByRole('link', { name: 'All files' })).toHaveAttribute('href', '/files')
})

test('keeps the facts, with a warning, when the backend stops answering', async () => {
  onGet('/api/artifacts/:id', customers)
  onGet('/api/artifacts', [customers])
  onGet('/api/artifacts/:id/lineage', noLinks)
  openApp(`/files/${customers.id}`)
  await screen.findByText(/No links found/)
  onGet('/api/artifacts/:id', {}, 503)
  await waitFor(() => expect(screen.getAllByRole('alert')[0]).toHaveTextContent('last data received'), AFTER_A_POLL)
  expect(screen.getByText('500 PANs')).toBeVisible()
})
