// The four data screens against the real backend: they show what it stored, and follow it without a reload.
import type { Page } from '@playwright/test'
import { type Backend, collectErrors, expect, markPage, test } from './helpers'

/** customers.csv moves through a private bucket into a public one, which raises an alert. */
async function leakThroughTwoCopies(backend: Backend) {
  const [customers, temp, data] = [backend.file('prod-data', 'customers.csv'), backend.file('team-data', 'temp.csv'), backend.file('public-site', 'data.csv')]
  await backend.upload('xena', customers, 50)
  await backend.copy('rahul', customers, temp)
  return backend.stored(await backend.copy('rahul', temp, data))
}

/** Yash pastes 40 values of Xena's file into a prompt, which is blocked. The log of his download can be late. */
async function leakThroughPrompt(backend: Backend, { downloadIsLate }: { downloadIsLate: boolean }) {
  const customers = backend.file('prod-data', 'customers.csv')
  await backend.stored(await backend.upload('xena', customers, 50))
  const download = await backend.read('yash', customers, downloadIsLate)
  if (!downloadIsLate) await backend.stored(download)
  const answer = await backend.prompt(`Summarise ${backend.folder}: ${(await backend.values(customers, 40)).join(', ')}`)
  expect(answer.status()).toBe(403)
  const prompt = await backend.stored(answer.headers()['x-event-id']!)
  const [alert] = await backend.alertsFor(prompt.event_id)
  return { download, prompt, alert: alert! }
}

const graph = (page: Page) => page.getByRole('group', { name: 'Lineage graph' })
const details = (page: Page) => page.getByRole('region', { name: 'Details of the selection' })
const row = (page: Page, text: string) => page.getByRole('row').filter({ hasText: text })

test('a new alert appears by itself and shows the whole path of the data', async ({ page, backend }) => {
  await page.goto('/alerts')
  const [customers, temp, data] = [`prod-data/${backend.folder}/customers.csv`, `team-data/${backend.folder}/temp.csv`, `public-site/${backend.folder}/data.csv`]
  await expect(page.getByRole('heading', { name: 'Alerts' })).toBeVisible()
  const expectNoReload = await markPage(page)

  await leakThroughTwoCopies(backend)

  // Only the public copy raises an alert.
  const alert = row(page, backend.folder)
  await expect(alert).toHaveCount(1)
  await expect(alert).toContainText(data)
  await expect(alert).toContainText('Critical')
  await alert.getByRole('link', { name: 'Sensitive data in a public bucket' }).click()

  await expect(page.getByRole('link', { name: data })).toBeVisible()
  await expect(graph(page).getByRole('button', { name: /^Copied in S3/ })).toHaveCount(2)
  const firstLink = graph(page).getByRole('button', { name: `Copied in S3, Certain: ${customers} to ${temp}` })
  const secondLink = graph(page).getByRole('button', { name: `Copied in S3, Certain: ${temp} to ${data}` })

  // The link into the file with the alert is explained first.
  await expect(secondLink).toHaveAttribute('aria-pressed', 'true')
  await expect(details(page)).toContainText(`Rahul copied ${temp} to ${data}.`)
  await firstLink.click()
  await expect(details(page)).toContainText(`Rahul copied ${customers} to ${temp}.`)
  await expect(details(page)).toContainText('Certain confidence.')
  await graph(page).getByRole('button', { name: /customers\.csv xena/ }).click()
  await expect(details(page).getByRole('heading', { name: customers })).toBeVisible()
  await expect(details(page)).toContainText('50 PANs')
  await expect(details(page)).toContainText('prod-data, private')
  await expectNoReload()
})

test('a late download adds the missing link to an alert that is already open', async ({ page, backend }) => {
  const { download, alert } = await leakThroughPrompt(backend, { downloadIsLate: true })
  await page.goto(`/alerts/${alert.id}`)
  await expect(page.getByRole('heading', { name: 'Sensitive data in an AI prompt' })).toBeVisible()
  await expect(page.getByText('No source is known yet.')).toBeVisible()
  await expect(graph(page).getByRole('button', { name: /^Matching values/ })).toHaveCount(0)
  const expectNoReload = await markPage(page)

  await backend.release(download)

  await expect(graph(page).getByRole('button', { name: `Matching values, Probable: prod-data/${backend.folder}/customers.csv to AI prompt` })).toBeVisible()
  await expect(details(page)).toContainText('40 of the 40 sensitive values in the prompt (100%) are also in the downloaded file.')
  await expect(page.getByText('No source is known yet.')).toBeHidden()
  await expectNoReload()
})

test('activity follows the backend, and an opened event stays open', async ({ page, backend }) => {
  const customers = backend.file('prod-data', 'customers.csv')
  await page.goto('/activity')
  await expect(page.getByRole('heading', { name: 'Activity' })).toBeVisible()
  const expectNoReload = await markPage(page)

  const eventId = await backend.upload('xena', customers, 5)
  const upload = page.getByRole('listitem').filter({ hasText: `Xena uploaded prod-data/${customers.key}` })
  await upload.getByRole('button').click()
  await expect(upload.getByText('arn:aws:iam::111122223333:user/xena', { exact: true })).toBeVisible()
  const json = JSON.parse(await upload.getByLabel('Event as JSON').innerText())
  expect(json).toEqual((await backend.stored(eventId)).payload)
  expect(json).toMatchObject({ event_id: eventId, action: 'OBJECT_UPLOADED', resource: customers })

  await backend.read('yash', customers)
  await expect(page.getByText(`Yash downloaded prod-data/${customers.key}`)).toBeVisible()
  await expect(upload.getByLabel('Event as JSON')).toBeVisible()
  await expectNoReload()
})

test('activity filters survive a reload and the Back button', async ({ page, backend }) => {
  const customers = backend.file('prod-data', 'customers.csv')
  await backend.upload('xena', customers, 5)
  await backend.read('yash', customers)
  await backend.stored(await backend.upload('yash', backend.file('team-data', 'mine.csv'), 5))
  await page.goto('/activity')
  await page.getByLabel('Person').selectOption('yash')
  await page.getByLabel('Action').selectOption('Uploaded')

  const expectFiltered = async () => {
    await expect(page.getByLabel('Person')).toHaveValue('yash')
    await expect(page.getByLabel('Action')).toHaveValue('OBJECT_UPLOADED')
    const mine = page.getByRole('listitem').filter({ hasText: backend.folder })
    await expect(mine).toHaveCount(1) // not Xena's upload, and not Yash's download
    await expect(mine).toContainText('Yash uploaded')
    return mine
  }
  await expectFiltered()
  await page.reload()
  const mine = await expectFiltered()
  await mine.getByRole('button').click()
  await mine.getByRole('link', { name: 'See this file and where it went' }).click()
  await expect(page.getByRole('heading', { name: `${backend.folder}/mine.csv` })).toBeVisible()
  await page.goBack()
  await expectFiltered()
})

test('files can be searched, and count new versions by themselves', async ({ page, backend }) => {
  const [customers, notes, open] = [backend.file('prod-data', 'customers.csv'), backend.file('team-data', 'notes.txt'), backend.file('public-site', 'open.csv')]
  await backend.upload('xena', customers, 20)
  await backend.upload('yash', notes, 0)
  await backend.stored(await backend.copy('rahul', customers, open))

  await page.goto('/files')
  await page.getByLabel('Search by bucket or file name').fill(backend.folder)
  const names = page.getByRole('row').getByRole('link')
  await expect(names).toHaveText([open.key, notes.key, customers.key])
  await expect(row(page, open.key)).toContainText('Public')
  await expect(row(page, customers.key)).toContainText('Private')
  await expect(row(page, customers.key)).toContainText('1 known move')

  // Its page shows where it went.
  await row(page, customers.key).getByRole('link').click()
  await expect(page.getByText('This is the only version.')).toBeVisible()
  await expect(graph(page).getByRole('button', { name: `Copied in S3, Certain: prod-data/${customers.key} to public-site/${open.key}` })).toBeVisible()
  await page.goBack()

  await expect(row(page, customers.key)).toContainText('1 version')
  await backend.upload('xena', customers, 30)
  await expect(row(page, customers.key)).toContainText('2 versions')
  await expect(row(page, customers.key)).toContainText('30 PANs')
})

test('the sensitive filter hides files without personal data', async ({ page, backend }) => {
  const [customers, notes] = [backend.file('prod-data', 'customers.csv'), backend.file('team-data', 'notes.txt')]
  await backend.upload('xena', customers, 20)
  await backend.stored(await backend.upload('yash', notes, 0))
  await page.goto(`/files?q=${backend.folder}`)
  await expect(row(page, notes.key)).toBeVisible()
  const checkedAfterClick = await page.getByLabel('Only files with sensitive data').evaluate((box: HTMLInputElement) => {
    box.click()
    return box.checked
  })
  expect(checkedAfterClick, 'the tick stays after a click').toBe(true)
  await expect(row(page, notes.key)).toHaveCount(0)
  await expect(row(page, customers.key)).toBeVisible()
})

test('a file without personal data shows nothing sensitive and raises no alert', async ({ page, backend }) => {
  const event = await backend.stored(await backend.upload('xena', backend.file('public-site', 'plain.csv'), 0))
  await page.goto(`/files?q=${backend.folder}`)
  await expect(row(page, 'plain.csv')).toContainText('Nothing sensitive')
  await expect(row(page, 'plain.csv')).toContainText('Scanned')
  expect(await backend.alertsFor(event.event_id)).toEqual([])
})

test('sensitive values never reach the browser', async ({ page, backend }) => {
  const { prompt } = await leakThroughPrompt(backend, { downloadIsLate: false })
  const secrets = await backend.values(backend.file('prod-data', 'customers.csv'), 50)
  expect(secrets).toHaveLength(50)

  const answers: Promise<string>[] = []
  page.on('response', (response) => {
    if (new URL(response.url()).pathname.startsWith('/api/')) answers.push(response.text())
  })
  const expectNoSecrets = async () => {
    const seen = [await page.content(), ...(await Promise.all(answers))].join('\n')
    expect(seen).toContain(backend.folder) // we are really looking at the data of this test
    expect(secrets.filter((secret) => seen.includes(secret))).toEqual([])
  }

  // Only one goto: a full page load could throw answers away before they are read.
  await page.goto(`/files?q=${backend.folder}`)
  await page.getByRole('link', { name: 'customers.csv' }).click()
  await expect(graph(page)).toBeVisible()
  await expectNoSecrets()

  await page.getByRole('link', { name: 'Activity' }).click()
  await page.getByRole('button', { name: `Xena uploaded prod-data/${backend.folder}` }).click()
  await page.getByRole('button', { name: 'Yash sent an AI prompt with 40 PANs: blocked' }).first().click()
  await expect(page.getByLabel('Event as JSON').filter({ hasText: prompt.event_id })).toContainText('[IN_PAN]')
  await expectNoSecrets()

  await page.getByRole('link', { name: 'See the alert this prompt raised' }).click()
  await expect(page.getByText(`Summarise ${backend.folder}: [IN_PAN], [IN_PAN]`)).toBeVisible()
  await expect(graph(page)).toBeVisible()
  await page.getByRole('link', { name: 'Alerts', exact: true }).click()
  await expect(page.getByRole('row').nth(1)).toBeVisible()
  await expectNoSecrets()
})

test('every screen fits a phone and causes no browser errors', async ({ page, backend }) => {
  const event = await leakThroughTwoCopies(backend)
  const [alert] = await backend.alertsFor(event.event_id)
  const errors = collectErrors(page)
  await page.setViewportSize({ width: 400, height: 800 })

  const expectFits = async () => {
    const width = await page.evaluate(() => document.documentElement.scrollWidth)
    expect(width, `${page.url()} must not scroll sideways`).toBeLessThanOrEqual(400)
  }
  for (const [address, ready] of [
    ['/alerts', row(page, backend.folder)],
    [`/alerts/${alert!.id}`, graph(page)],
    [`/files?q=${backend.folder}`, row(page, 'data.csv')],
    [`/files/${event.artifact_id}`, graph(page)],
    ['/playground', page.getByRole('button', { name: 'Upload the file' })],
    ['/activity', page.getByRole('button', { name: `Rahul copied team-data/${backend.folder}` })],
  ] as const) {
    await page.goto(address)
    await expect(ready).toBeVisible()
    await expectFits()
  }
  // The long JSON of an opened event is the widest content of all.
  await page.getByRole('button', { name: `Rahul copied team-data/${backend.folder}` }).click()
  await expect(page.getByLabel('Event as JSON')).toBeVisible()
  await expectFits()
  expect(errors).toEqual([])
})
