import react from '@vitejs/plugin-react'
import { defineConfig } from 'vitest/config'

// "npm run dev" shows code changes at once and uses the backend of the running Docker stack.
const backend = 'http://127.0.0.1:3000'
const proxy = { '/api': backend, '/sim': backend, '/gateway': backend }

export default defineConfig({
  plugins: [react()],
  server: { port: 5173, proxy },
  test: {
    environment: 'jsdom',
    include: ['src/**/*.test.{ts,tsx}'],
    setupFiles: 'src/test/setup.ts',
    restoreMocks: true,
  },
})
