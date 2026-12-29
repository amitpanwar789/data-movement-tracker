// Parts of the real system stop while someone looks at the screens. Nothing may be lost, and every page must recover alone.
import { compose, expect, heal, markPage, replaceContainer, test } from './helpers'

test.describe.configure({ mode: 'serial', timeout: 180_000 })
test.afterEach(async ({ request }) => heal(request))

const STILL_SHOWN = 'The backend is not answering. This is the last data received.'

test('an open page keeps its data while the processor is down, then catches up', async ({ page, backend }) => {
  const [before, during] = [backend.file('team-data', 'before.csv'), backend.file('team-data', 'during.csv')]
  await backend.stored(await backend.upload('xena', before, 5))
  await page.goto('/activity')
  await expect(page.getByText(before.key)).toBeVisible()
  const expectNoReload = await markPage(page)

  await compose('stop', 'processor')
  await expect(page.getByRole('alert')).toHaveText(STILL_SHOWN)
  await expect(page.getByText(before.key)).toBeVisible()
  await backend.upload('xena', during, 5) // waits in Kafka

  await compose('start', 'processor')
  await expect(page.getByText(during.key)).toBeVisible({ timeout: 60_000 })
  await expect(page.getByRole('alert')).toBeHidden()
  await expectNoReload()
})

test('a page opened while the processor is down says so, then loads by itself', async ({ page, backend }) => {
  const file = backend.file('public-site', 'data.csv')
  await backend.stored(await backend.upload('xena', file, 5))
  await compose('stop', 'processor')

  await page.goto('/alerts')
  await expect(page.getByRole('alert')).toContainText('Could not load this from the backend. Trying again every few seconds.')
  const expectNoReload = await markPage(page)

  await compose('start', 'processor')
  await expect(page.getByRole('row').filter({ hasText: file.key })).toBeVisible({ timeout: 60_000 })
  await expect(page.getByRole('alert')).toBeHidden()
  await expectNoReload()
})

test('a prompt that cannot be recorded is refused, and works again after Kafka is back', async ({ page, backend }) => {
  await compose('stop', 'kafka')
  const refused = await backend.prompt(`refused ${backend.folder}`)
  expect(refused.status()).toBe(503)

  await compose('start', 'kafka')
  await expect.poll(async () => (await backend.prompt('Is it back?')).status(), { timeout: 60_000 }).toBe(200)
  await page.goto('/activity?action=PROMPT_SUBMITTED')
  const latest = page.getByRole('listitem').first()
  await expect(latest).toContainText('Yash sent an AI prompt with nothing sensitive: allowed')

  const accepted = await backend.prompt(`accepted ${backend.folder} AAAPA1234A AAAPA1234B AAAPA1234C`)
  expect(accepted.status()).toBe(200)
  await expect(latest).toContainText('Yash sent an AI prompt with 3 PANs: allowed')
  await latest.getByRole('button').click()
  await expect(latest.getByLabel('Event as JSON')).toContainText(`accepted ${backend.folder} [IN_PAN]`)

  // Kafka keeps the order. If the refused prompt had been recorded, it would be stored before this one.
  await backend.stored(accepted.headers()['x-event-id']!)
  const record = JSON.stringify(await backend.latestEvents())
  expect(record).toContain(`accepted ${backend.folder}`)
  expect(record).not.toContain(`refused ${backend.folder}`)
})

test('nginx finds the processor again after its container is replaced', async ({ page, backend }) => {
  await page.goto('/files')
  await expect(page.getByRole('heading', { name: 'Files' })).toBeVisible()
  await page.getByLabel('Search by bucket or file name').fill(backend.folder)
  await expect(page.getByText('No files match.')).toBeVisible()

  await replaceContainer('processor')

  const file = backend.file('team-data', 'after.csv')
  await backend.upload('xena', file, 5)
  await expect(page.getByRole('link', { name: file.key })).toBeVisible({ timeout: 60_000 })
  await expect(page.getByRole('alert')).toBeHidden()
})
