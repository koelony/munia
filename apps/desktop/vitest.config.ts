import { configDefaults, defineConfig } from 'vitest/config'
import react from '@vitejs/plugin-react'

export default defineConfig(({ mode }) => ({
  plugins: [react()],
  test: {
    environment: 'jsdom',
    env: { MUNIA_CLOUD_INTEGRATION: String(mode === 'cloud-integration') },
    coverage: {
      provider: 'v8',
      include: ['src/**/*.{ts,tsx}'],
      reporter: ['text-summary', 'json-summary', 'lcov'],
    },
    include: ['src/**/*.test.{ts,tsx}', 'scripts/**/*.test.mjs'],
    exclude: [
      ...configDefaults.exclude,
      ...(process.platform === 'darwin' ? [] : ['**/*.macos.test.{ts,tsx}']),
      ...(process.platform === 'win32' ? [] : ['**/*.windows.test.{ts,tsx}']),
    ],
    maxWorkers: 4,
    setupFiles: ['src/test-setup.ts'],
    // Plan `ask-panel-select-text`: a test reads globals.css (?raw) to check selectable styles.
    css: { include: [/globals\.css/] },
  },
}))
