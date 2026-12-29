import { defineConfig } from '@playwright/test'

/** Browser tests against the whole running system. Start it first: docker compose up -d --build --wait */
export default defineConfig({
  testDir: 'e2e',
  timeout: 90_000,
  expect: { timeout: 20_000 }, // an event passes through Kafka before the screen can change
  workers: 1, // some tests stop shared containers
  reporter: process.env.CI ? 'github' : 'list',
  use: {
    baseURL: process.env.UI_URL ?? 'http://127.0.0.1:3000',
    timezoneId: 'UTC',
    screenshot: 'only-on-failure',
    // Set this to use a browser that is already installed instead of Playwright's own.
    launchOptions: { executablePath: process.env.CHROMIUM_PATH },
  },
})
