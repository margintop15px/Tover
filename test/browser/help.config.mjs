import { defineConfig, devices } from '@playwright/test';

// Not part of `npm test`: run `npm run help:screenshots` when a help screen changes.
const port = Number(process.env.TOVER_HELP_PORT || 33319);
export default defineConfig({
  testDir: '.', testMatch: ['help.spec.mjs'], outputDir: 'test-results/help',
  fullyParallel: false, workers: 1, timeout: 90_000, reporter: 'list',
  use: { ...devices['Desktop Chrome'], viewport: { width: 1280, height: 800 }, colorScheme: 'light', baseURL: `http://127.0.0.1:${port}` },
  webServer: { command: `node start-server.mjs production ${port}`, url: `http://127.0.0.1:${port}`, reuseExistingServer: false, timeout: 120_000 },
});
