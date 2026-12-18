import { test } from '@playwright/test';
import { fileURLToPath } from 'node:url';
import { signIn } from './auth.fixture.mjs';

// Screenshots for resources/help articles, one set per interface language.
const images = fileURLToPath(new URL('../../resources/public/help/img/', import.meta.url));
// ponytail: stock and operations are empty on the fixture server; add them once the spec seeds data.
const screens = [['marketplace', '/settings']];

for (const [language, locale] of [['ru', 'ru-RU'], ['en', 'en-US']]) {
  test.describe(language, () => {
    test.use({ locale });
    test(`help screenshots (${language})`, async ({ page }) => {
      await signIn(page);
      for (const [slug, path] of screens) {
        await page.goto(path);
        // The realtime stream keeps the network busy; wait for the page, then let tables draw.
        await page.locator('#page-content').waitFor();
        await page.waitForTimeout(1500);
        await page.screenshot({ path: `${images}${language}/${slug}.png` });
      }
    });
  });
}
