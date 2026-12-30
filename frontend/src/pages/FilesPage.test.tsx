import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { BrowserRouter } from 'react-router'
import { expect, test } from 'vitest'
import type { TrackedFile } from '../api/types'
import { App } from '../App'
import { Providers } from '../Providers'
import { customersFile, publicFile } from '../test/data'
import { openApp } from '../test/render'
import { onGet } from '../test/server'

const AFTER_A_POLL = { timeout: 4000 } // the screen asks again every 2 seconds
const row = async (name: string) => (await screen.findByRole('link', { name })).closest('tr')!

test('shows one row per file, with what was found and where it went', async () => {
  onGet('/api/files', [{ ...publicFile, deleted_at: '2027-01-04T11:00:00Z' }, { ...customersFile, versions: 3 }])
  openApp('/files')
  const customers = await row('customers.csv')
  expect(within(customers).getByRole('link')).toHaveAttribute('href', `/files/${customersFile.id}`)
  for (const text of ['prod-data', 'Private', '500 PANs', 'Scanned', '3 versions', '2 known moves', 'xena']) expect(customers).toHaveTextContent(text)
  expect(customers).not.toHaveTextContent('Deleted')
  for (const text of ['public-site', 'Public', '1 version', 'No known moves', 'rahul', 'Deleted']) expect(await row('data.csv')).toHaveTextContent(text)
})

test.each<[TrackedFile['scan_status'], TrackedFile['scan_reason'], string, string]>([
  ['PENDING', null, 'Not read yet', 'Not known'],
  ['SCANNED', null, 'Scanned', 'Nothing sensitive'],
  ['HASH_ONLY', 'NO_TEXT', 'No text in it, as in an image, a video or a scan', 'Not known'],
  ['HASH_ONLY', 'LOCKED', 'Protected with a password', 'Not known'],
  ['FAILED', null, 'Could not be read yet, retrying', 'Not known'],
])('explains the scan status %s %s', async (scan_status, scan_reason, reason, found) => {
  onGet('/api/files', [{ ...customersFile, scan_status, scan_reason, findings: [] }])
  openApp('/files')
  const file = await row('customers.csv')
  expect(file).toHaveTextContent(reason)
  expect(file).toHaveTextContent(found)
})

test('search and the checkbox are sent to the server and kept in the address', async () => {
  const calls = onGet('/api/files', (url) => (url.searchParams.has('q') ? [customersFile] : [customersFile, publicFile]))
  window.history.replaceState(null, '', '/files')
  render(<Providers retry={false}><BrowserRouter><App /></BrowserRouter></Providers>)
  const user = userEvent.setup()
  await row('data.csv')

  await user.type(screen.getByRole('searchbox'), '100%_a')
  await waitFor(() => expect(screen.queryByRole('link', { name: 'data.csv' })).not.toBeInTheDocument())
  // One request for the whole text, not one per letter.
  expect(new Set(calls.map((url) => url.searchParams.get('q')))).toEqual(new Set([null, '100%_a']))

  await user.click(screen.getByRole('checkbox', { name: 'Only files with sensitive data' }))
  await waitFor(() => expect(calls.at(-1)!.searchParams.get('sensitive')).toBe('true'))
  const address = new URLSearchParams(window.location.search)
  expect(Object.fromEntries(address)).toEqual({ q: '100%_a', sensitive: 'true' })

  // "Files" in the top bar goes to the unfiltered list, so the box must empty too.
  await user.click(screen.getByRole('link', { name: 'Files' }))
  await waitFor(() => expect(screen.getByRole('searchbox')).toHaveValue(''))
  expect(screen.getByRole('checkbox')).not.toBeChecked()
  expect(await row('data.csv')).toBeVisible()
})

test('ticking the checkbox while a search is still waiting keeps both', async () => {
  const calls = onGet('/api/files', [customersFile])
  const { user } = openApp('/files')
  await row('customers.csv')
  await user.type(screen.getByRole('searchbox'), 'cust')
  await user.click(screen.getByRole('checkbox'))
  await waitFor(() => expect(calls.at(-1)!.search).toBe('?limit=200&q=cust&sensitive=true'))
})

test('reads the filters from the address', async () => {
  const calls = onGet('/api/files', [customersFile])
  openApp('/files?q=cust&sensitive=true')
  await row('customers.csv')
  expect(calls[0]!.search).toBe('?limit=200&q=cust&sensitive=true')
  expect(screen.getByRole('searchbox')).toHaveValue('cust')
  expect(screen.getByRole('checkbox')).toBeChecked()
})

test('tells "nothing yet" apart from "nothing matches"', async () => {
  onGet('/api/files', [])
  const { user } = openApp('/files?q=zebra')
  expect(await screen.findByText(/No files match/)).toBeVisible()
  await user.click(screen.getByRole('button', { name: 'Clear filters' }))
  expect(await screen.findByText(/No files yet/)).toBeVisible()
  expect(screen.getByRole('searchbox')).toHaveValue('')
  expect(within(screen.getByRole('main')).getByRole('link', { name: 'Playground' })).toHaveAttribute('href', '/playground')
})

test('says so when only the latest files are shown', async () => {
  onGet('/api/files', Array.from({ length: 200 }, (_, n) => ({ ...customersFile, id: String(n) })))
  openApp('/files')
  expect(await screen.findByText('Only the latest 200 files are shown.')).toBeVisible()
})

test('follows the backend, and keeps the rows with a warning when it stops answering', async () => {
  let answer = [customersFile]
  onGet('/api/files', () => answer)
  openApp('/files')
  await row('customers.csv')
  answer = [publicFile, customersFile]
  expect(await screen.findByRole('link', { name: 'data.csv' }, AFTER_A_POLL)).toBeVisible()
  onGet('/api/files', {}, 503)
  expect(await screen.findByRole('alert', {}, AFTER_A_POLL)).toHaveTextContent('last data received')
  expect(await row('data.csv')).toBeVisible()
}, 10_000)
