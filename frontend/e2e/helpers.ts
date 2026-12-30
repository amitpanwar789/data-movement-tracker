// Lets a test act on the real backend, the way AWS, a developer or an outage would.
import { execFile } from 'node:child_process'
import { resolve } from 'node:path'
import { promisify } from 'node:util'
import { type APIRequestContext, type APIResponse, type Page, test as base, expect } from '@playwright/test'
import type { Alert, Person, SimObject, Step, TrackedEvent } from '../src/api/types'

export { expect }

/** Adds "backend" to every test that asks for it. Each test gets its own folder, so tests never see each other's files. */
export const test = base.extend<{ backend: Backend }>({
  backend: async ({ request }, use) => use(new Backend(request)),
})

export class Backend {
  readonly folder = `play-${Math.random().toString(36).slice(2, 10)}`
  private readonly request: APIRequestContext

  constructor(request: APIRequestContext) {
    this.request = request
  }

  file = (bucket: SimObject['bucket'], name: string): SimObject => ({ bucket, key: `${this.folder}/${name}` })

  // The simulator stands in for AWS. Each of these returns the ID that the event will have.
  upload = (person: Person, target: SimObject, count: number) => this.simulate('uploads', { person, ...target, count })
  copy = (person: Person, source: SimObject, target: SimObject) => this.simulate('copies', { person, source, target })
  read = (person: Person, source: SimObject, hold = false) => this.simulate('reads', { person, source, hold })
  release = (eventId: string) => this.simulate(`held/${eventId}/release`, {})

  private async simulate(path: string, data: object): Promise<string> {
    const response = await this.request.post(`/sim/${path}`, { data })
    expect(response.status(), await response.text()).toBe(200)
    return ((await response.json()) as Step).event_id
  }

  /** The generated PANs in a file. Only the simulator may ever show them. */
  async values(source: SimObject, count: number): Promise<string[]> {
    const response = await this.request.get('/sim/values', { params: { ...source, count } })
    expect(response.status()).toBe(200)
    return response.json()
  }

  /** Yash sends a prompt through the real gateway. */
  prompt = (text: string): Promise<APIResponse> =>
    this.request.post('/gateway/v1/chat/completions', {
      headers: { Authorization: 'Bearer demo-key-yash' },
      data: { model: 'demo-model', messages: [{ role: 'user', content: text }] },
    })

  /** Waits until the event has gone through Kafka and the processor, and its file is read. Only then can there be an alert. */
  async stored(eventId: string): Promise<TrackedEvent> {
    const read = () => this.request.get(`/api/events/${encodeURIComponent(eventId)}`)
    await expect.poll(async () => (await read()).status(), { message: `event ${eventId} is stored`, timeout: 60_000 }).toBe(200)
    const event = (await (await read()).json()) as TrackedEvent
    if (event.artifact_id) {
      const scanStatus = async () => (await (await this.request.get(`/api/artifacts/${event.artifact_id}`)).json()).scan_status
      await expect.poll(scanStatus, { message: `the file of ${eventId} is read`, timeout: 60_000 }).not.toBe('PENDING')
    }
    return event
  }

  async alertsFor(eventId: string): Promise<Alert[]> {
    return (await this.request.get('/api/alerts', { params: { event_id: eventId } })).json()
  }

  async latestEvents(): Promise<TrackedEvent[]> {
    return (await this.request.get('/api/events', { params: { limit: 500 } })).json()
  }
}

// Outages

const run = promisify(execFile)
const REPO = resolve(import.meta.dirname, '../..')

async function docker(...args: string[]): Promise<string> {
  return (await run('docker', args, { cwd: REPO, timeout: 120_000 })).stdout.trim()
}

/** compose('stop', 'kafka') is "docker compose stop kafka". A COMPOSE_FILE variable is respected. */
export const compose = (...args: string[]) => docker('compose', ...args)

const addressOf = (container: string) =>
  docker('inspect', '-f', '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}', container)

/**
 * Replaces a container, and makes sure that the new one has another address. Docker would often hand
 * out the old address again, so extra containers take it first.
 */
export async function replaceContainer(service: string) {
  const oldAddress = await addressOf(await compose('ps', '-q', service))
  await compose('stop', service)
  const extras: string[] = []
  try {
    while (extras.length < 10) {
      const extra = await compose('run', '-d', '--no-deps', 'fake-ai')
      extras.push(extra)
      if ((await addressOf(extra)) === oldAddress) break
    }
    await compose('up', '-d', '--no-build', '--force-recreate', '--no-deps', service)
  } finally {
    await docker('rm', '-f', ...extras)
  }
  expect(await addressOf(await compose('ps', '-q', service))).not.toBe(oldAddress)
}

const SERVICES = ['postgres', 'kafka', 'processor', 'ai-gateway', 'fake-ai', 's3-connector', 'simulator', 'frontend']

/** Starts whatever a test stopped, and waits until it works. Run it after every outage test, also after a failed one. */
export async function heal(request: APIRequestContext) {
  await compose('up', '-d', '--no-build', '--no-recreate', '--wait', ...SERVICES)
  await expect.poll(async () => (await request.get('/api/events?limit=1')).status(), { timeout: 60_000 }).toBe(200)
}

// Checks on the page

/** Puts a mark on the page that a reload would wipe. The function that it returns checks that the mark is still there. */
export async function markPage(page: Page) {
  await page.evaluate(() => document.documentElement.setAttribute('data-mark', 'same page'))
  return () => expect(page.locator('html'), 'the page was not reloaded').toHaveAttribute('data-mark', 'same page')
}

/** Everything the browser complains about, including a violated Content-Security-Policy. The list fills up later. */
export function collectErrors(page: Page): string[] {
  const errors: string[] = []
  page.on('console', (message) => {
    if (message.type() === 'error') errors.push(`${message.text()} (${message.location().url})`)
  })
  page.on('pageerror', (error) => errors.push(String(error)))
  return errors
}
