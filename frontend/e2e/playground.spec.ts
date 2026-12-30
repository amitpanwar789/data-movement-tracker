// The Playground, used like a person would: press each button and read what the real backend did.
import type { Page } from '@playwright/test'
import { collectErrors, compose, expect, heal, test } from './helpers'

const press = (page: Page, button: string) => page.getByRole('button', { name: button, exact: true }).click()
const setSlider = (page: Page, label: RegExp, value: number) => page.getByRole('slider', { name: label }).fill(String(value))
const prediction = (page: Page) => page.getByRole('group', { name: 'Prediction' })
const whatHappened = (page: Page) => page.getByRole('region', { name: 'What happened' })
const lineage = (page: Page) => page.getByRole('region', { name: 'Lineage so far' })
const currentStep = (page: Page) => page.getByRole('listitem').and(page.locator('[aria-current="step"]')).filter({ has: page.getByRole('button') })

async function open(page: Page, scenario: string) {
  await page.goto('/playground')
  await press(page, scenario)
}

/** Follows the link of the shown alert, which opens a new tab. */
async function openAlert(page: Page): Promise<Page> {
  const newTab = page.context().waitForEvent('page')
  await whatHappened(page).getByRole('link', { name: 'Open alert in a new tab' }).click()
  return newTab
}

test('copy to a public bucket: raises an alert with the whole path', async ({ page }) => {
  await open(page, 'Copy to a public bucket')
  await press(page, 'Upload the file')
  await expect(whatHappened(page)).toContainText('500 PANs')
  await press(page, 'Copy to team-data')
  await expect(whatHappened(page)).toContainText('Copied in S3, confidence certain')
  await expect(whatHappened(page)).toContainText('AlertNone')
  await press(page, 'Copy to public-site')
  await expect(whatHappened(page)).toContainText('sensitive-file-in-public-bucket')
  await expect(lineage(page).getByRole('button', { name: /^Copied in S3, Certain/ })).toHaveCount(2)

  const target = await whatHappened(page).getByText(/^public-site\/play-\w+\/data\.csv$/).innerText()
  const alert = await openAlert(page)
  await expect(alert.getByRole('heading', { name: 'Sensitive data in a public bucket' })).toBeVisible()
  await expect(alert.getByRole('link', { name: target })).toBeVisible()
})

for (const { keep, add, predicted, link, outcome } of [
  { keep: 100, add: 0, predicted: 'Should be linked, confidence high.', link: 'Same content, confidence high', outcome: 'Correct: linked' },
  { keep: 60, add: 20, predicted: 'Should be linked, confidence probable.', link: /Similar content \(7\d% of the new file is known\), confidence probable/, outcome: 'Correct: linked' },
  { keep: 40, add: 60, predicted: 'Should be linked, confidence possible.', link: /Similar content \(\d\d% of the new file is known\), confidence possible/, outcome: 'Correct: linked' },
  { keep: 10, add: 10, predicted: 'Should be linked, confidence probable.', link: 'Matching values (10 of 20), confidence probable', outcome: 'Correct: linked' },
  { keep: 10, add: 11, predicted: 'Should not be linked.', link: 'No known source', outcome: 'Correct: no link' },
  { keep: 9, add: 0, predicted: 'Should not be linked.', link: 'No known source', outcome: 'Correct: no link' },
]) {
  test(`edit on a laptop: ${keep} rows kept and ${add} added`, async ({ page }) => {
    await open(page, 'Edit on a laptop, then upload')
    await press(page, 'Upload the file')
    await press(page, 'Download the file')
    await press(page, 'Edit the file')
    await expect(whatHappened(page)).toContainText('Nothing reached the system.')

    await setSlider(page, /^Rows kept from the original/, keep)
    await setSlider(page, /^New rows added/, add)
    await expect(prediction(page)).toContainText(predicted)
    await press(page, 'Upload report.csv')
    await expect(whatHappened(page)).toContainText(link)
    await expect(whatHappened(page)).toContainText(`${outcome}, as expected.`)
  })
}

test('a Word file that is edited and saved as PDF is linked by its text', async ({ page }) => {
  await open(page, 'Word file, edited and saved as PDF')
  await press(page, 'Upload the Word file')
  await press(page, 'Download the file')
  await press(page, 'Edit and save as PDF')
  await expect(whatHappened(page)).toContainText('Nothing reached the system.')
  await press(page, 'Upload final.pdf')
  await expect(whatHappened(page)).toContainText(/Similar content \(8\d% of the new file is known\), confidence probable/)
  await expect(whatHappened(page)).toContainText('Correct: linked, as expected.')

  await lineage(page).getByRole('button', { name: /^Similar content, Probable/ }).click()
  await expect(lineage(page)).toContainText(/Yash downloaded prod-data\/play-\w+\/policy\.docx on .* 8\d% of the text in the new file is also in the downloaded file/)
})

test('paste into an AI prompt: 40 PANs are blocked and linked to the file', async ({ page }) => {
  await open(page, 'Paste into an AI prompt')
  await press(page, 'Upload the file')
  await press(page, 'Download the file')
  await expect(prediction(page)).toContainText('It has 40 PANs')
  await expect(prediction(page)).toContainText('Should be blocked.')
  await press(page, 'Send the prompt')
  await expect(whatHappened(page)).toContainText('Nothing was sent to the AI provider.')
  await expect(whatHappened(page)).toContainText('Matching values (40 of 40), confidence probable')
  await expect(whatHappened(page)).toContainText('Correct: linked, as expected.')

  const alert = await openAlert(page)
  await expect(alert.getByRole('heading', { name: 'Sensitive data in an AI prompt' })).toBeVisible()
  await expect(alert.getByRole('region', { name: 'Details of the selection' })).toContainText('40 of the 40 sensitive values')
})

test('paste into an AI prompt: an edited prompt with 4 PANs is allowed, and Restart starts again', async ({ page }) => {
  await open(page, 'Paste into an AI prompt')
  await press(page, 'Upload the file')
  await press(page, 'Download the file')
  const prompt = page.getByRole('textbox', { name: 'Prompt, which you can edit' })
  await expect(prompt).toHaveValue(/^Summarise these customers: \w{10}, /)
  const fourPans = (await prompt.inputValue()).match(/[A-Z]{5}\d{4}[A-Z]/g)!.slice(0, 4)
  await prompt.fill(`Are these valid? ${fourPans.join(' ')}`)
  await expect(prediction(page)).toContainText('It has 4 PANs')
  await expect(prediction(page)).toContainText('Should be allowed, and sent unredacted.')
  await press(page, 'Send the prompt')
  await expect(whatHappened(page)).toContainText('Sent to the AI provider as written, with nothing redacted.')
  await expect(whatHappened(page)).toContainText('Correct: no link, as expected.')
  await expect(whatHappened(page)).toContainText('AlertNone')

  await press(page, 'Restart')
  await expect(currentStep(page)).toContainText('Xena uploads customers.csv')
  await expect(whatHappened(page)).toContainText('Press the button in step 1.')
  await expect(lineage(page)).toContainText('No file is stored yet.')
})

test('a late download log adds the missing link', async ({ page }) => {
  const errors = collectErrors(page)
  await open(page, 'The download is reported late')
  await press(page, 'Upload the file')
  await press(page, 'Download, hold the log back')
  await expect(whatHappened(page)).toContainText('The simulator is holding this log back.')
  await expect(prediction(page)).toContainText('The link can only appear after the download log arrives.')
  await press(page, 'Send the prompt')
  await expect(whatHappened(page)).toContainText('No link yet, because the download log has not arrived.')

  await press(page, 'Deliver the late download log')
  await expect(whatHappened(page)).toContainText('Matching values (40 of 40), confidence probable')
  await expect(whatHappened(page)).toContainText('Correct: linked, as expected.')
  await expect(lineage(page).getByRole('button', { name: /^Matching values, Probable/ })).toBeVisible()

  // The page asks for each event until it is stored (404 before that), and the block itself is a 403. The browser logs both.
  const expected = /status of (404 .*\/api\/events\/|403 .*\/gateway\/)/
  expect(errors.filter((error) => !expected.test(error))).toEqual([])
})

test.describe('when the processor stops', () => {
  test.describe.configure({ timeout: 180_000 })
  test.afterEach(async ({ request }) => heal(request))

  test('a scenario waits and says why, then goes on by itself', async ({ page }) => {
    await open(page, 'Copy to a public bucket')
    await press(page, 'Upload the file')
    await expect(page.getByRole('button', { name: 'Copy to team-data' })).toBeEnabled()

    await compose('stop', 'processor')
    await press(page, 'Copy to team-data')
    await expect(whatHappened(page)).toContainText('The processor API is not answering.')
    await expect(page.getByRole('button', { name: 'Copy to public-site' })).toBeDisabled()

    await compose('start', 'processor')
    await expect(whatHappened(page)).toContainText('Copied in S3, confidence certain', { timeout: 60_000 })
    await press(page, 'Copy to public-site')
    await expect(whatHappened(page)).toContainText('sensitive-file-in-public-bucket')
  })
})
