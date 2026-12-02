import { expect, test } from '@playwright/test';
import { signIn } from './auth.fixture.mjs';

// Marketplace 7 · Unified preview: every synced Ozon operation waits on the Operations page as a pending entry, unchecked
// in Preview. The fixture (start-server.mjs) seeds S1 (3 kettles sold from Khorugvino, 1 in stock), U1 (a grater and 2
// peelers sold from Pushkino, all unknown to Tover), M1 (a supply of a kettle from Khorugvino to Tver) and a detected
// move of 5 sieves from Hub A to Hub B. Its loop proposes them each second and simulates later syncs. The tests share
// one server and run in order: the pick in one test is what the next one submits.
test.describe.configure({ mode: 'serial' });

const sale = 'import:browser-ozon:fbo-posting:S1';
const unknown = 'import:browser-ozon:fbo-posting:U1';
const supply = 'import:browser-ozon:supply:M1';
const sourceless = 'import:browser-ozon:supply:M2';
const resold = 'import:browser-ozon:fbo-posting:U2';
const later = 'import:browser-ozon:fbo-posting:S2';
const move = 'move:browser-ozon|browser-item-7|browser-m0|browser-hub-a|browser-hub-b';
const line = (entry, key = '1') => `${entry}|${entry.replace(/^import:/, '')}/${key}`;

const grid = page => page.locator('#operations-grid');
const workbench = page => page.locator('operations-workbench');
const cell = (page, row, key) => grid(page).locator(`tr[data-row-id="${row}"] td[data-column-key="${key}"]`);
const box = (page, entry) => grid(page).locator(`input[data-review-entry="${entry}"]`);
const pendingIds = page => workbench(page).evaluate(node => node.model.pending.map(entry => entry['entry-id']));

const idle = page => expect.poll(() => workbench(page).evaluate(node => !node.pending && node.queued.size === 0
  && node.tableRequest && node.handled?.has(node.tableRequest))).toBe(true);

async function ready(page) {
  await expect.poll(() => grid(page).evaluate(node => Boolean(node.worksheet))).toBe(true);
  await idle(page);
}

// Opens Operations in Preview once intake (each second) has proposed `entries`.
async function preview(page, entries) {
  await expect.poll(async () => {
    await page.goto('/operations');
    await ready(page);
    return pendingIds(page);
  }, { message: `${entries.join(', ')} proposed`, timeout: 30_000, intervals: [1000] }).toEqual(expect.arrayContaining(entries));
  if (await page.locator('.stock-pending-filter').getAttribute('aria-pressed') !== 'true') {
    await page.locator('.stock-pending-filter').click();
    await idle(page);
  }
  await expect(page.locator('.stock-pending-filter')).toHaveAttribute('aria-pressed', 'true');
}

// Ticks `entries` only.
async function tickOnly(page, entries) {
  for (const id of await workbench(page).evaluate(node => node.selected)) {
    if (!entries.includes(id)) await box(page, id).uncheck();
  }
  for (const id of entries) await box(page, id).check();
}

async function editor(page, row, path, selector) {
  const control = grid(page).locator(`td[data-entry-id="${row}"][data-path="${path}"] ${selector}`);
  await expect(async () => {
    if (!(await control.isVisible())) await grid(page).evaluate((node, { row, path }) => node.focusField(row, path), { row, path });
    await expect(control).toBeVisible({ timeout: 250 });
  }).toPass({ timeout: 5000 });
  return control;
}

async function submit(page) {
  await expect(page.locator('.stock-submit')).toBeEnabled();
  await page.locator('.stock-submit').click();
  await expect(page.locator('.stock-pending-filter')).toHaveAttribute('aria-pressed', 'false');
  await idle(page);
}

function watch(page) {
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  page.on('dialog', dialog => dialog.accept());
  return errors;
}

test('ozon rows are unchecked in preview', async ({ page }) => {
  const errors = watch(page);
  await signIn(page);
  await preview(page, [sale, unknown, supply, move]);
  for (const id of [sale, unknown, supply, move]) {
    await expect(box(page, id)).not.toBeChecked();
    const first = await grid(page).evaluate((node, id) => node.model.rows.find(row => row.groupId === id).id, id);
    await expect(cell(page, first, 'source')).toHaveText('Ozon · Browser shop');
  }
  await expect(cell(page, line(sale), 'kind')).toHaveText('Sale');
  await expect(cell(page, line(supply), 'kind')).toHaveText('Transfer');
  // Nothing is ticked, so nothing is checked: only M2's missing source warehouse is marked, by the proposal.
  await expect(grid(page).locator('.stock-finding')).toHaveClass([/stock-finding-missing/]);
  await expect(grid(page).locator('.stock-finding')).toHaveAttribute('data-column-key', 'warehouse');
  // The Kettle's Ozon picture sits in its «Товар» cell, on Operations and on Stock.
  await expect(cell(page, line(sale), 'product').locator('img.inventory-thumb')).toHaveCount(1);
  await expect(cell(page, line(sale), 'product').locator('img.inventory-thumb')).toHaveAttribute('src', /^data:image\/gif/);
  await page.goto('/');
  await expect(page.locator('#stock-grid img.inventory-thumb').first()).toBeAttached();
  expect(errors).toEqual([]);
});

test('ticking an unknown row shows will-be-created badges', async ({ page }) => {
  const errors = watch(page);
  await signIn(page);
  await preview(page, [unknown]);
  const grater = line(unknown, '1');
  const peeler = line(unknown, '2');
  // The badges show before the row is ticked, and stay once it is.
  await expect(cell(page, grater, 'product')).toHaveText('Grater (Ozon)');
  await tickOnly(page, [unknown]);
  await expect(box(page, unknown)).toBeChecked();
  await expect(cell(page, grater, 'product')).toHaveText('Grater (Ozon)');
  await expect(cell(page, peeler, 'product')).toHaveText('Peeler (Ozon)');
  await expect(cell(page, grater, 'warehouse')).toHaveText('Pushkino');
  await expect(cell(page, peeler, 'warehouse')).toHaveText('Pushkino');
  // Marked by a corner, not by text in the cell.
  for (const [row, key] of [[grater, 'product'], [peeler, 'product'], [grater, 'warehouse']]) {
    await expect(cell(page, row, key)).toHaveClass(/operations-will-create/);
    await expect(cell(page, row, key)).toHaveAttribute('title', 'Will be created on submit');
  }
  // The selection check finds nothing that blocks Submit.
  await expect.poll(() => workbench(page).evaluate(node => node.checks)).toBeGreaterThan(0);
  await expect(grid(page).locator(`tr[data-row-id^="${unknown}|"] .stock-finding-error`)).toHaveCount(0);
  await expect(page.locator('.stock-submit')).toBeEnabled();
  await box(page, unknown).uncheck();
  expect(errors).toEqual([]);
});

test('pick an existing product for an unrecognised row', async ({ page }) => {
  const errors = watch(page);
  await signIn(page);
  await preview(page, [unknown]);
  const peeler = line(unknown, '2');
  const choice = await editor(page, peeler, 'item', '.inventory-goods-choice');
  await expect(choice.locator('option').filter({ hasText: /^Teapot$/ })).toHaveCount(1);
  // Round 2: the product itself is offered as a new variant too.
  await expect(choice.locator('option').filter({ hasText: /^Teapot — new variant$/ })).toHaveCount(1);
  await choice.selectOption({ label: 'Teapot' });
  await idle(page);
  await expect(cell(page, peeler, 'product')).toHaveText('Teapot');
  await expect(cell(page, peeler, 'product')).not.toHaveClass(/operations-will-create/);
  // The other line and the warehouse still name what Submit will create; a reload keeps the pick.
  await expect(cell(page, line(unknown, '1'), 'product')).toHaveText('Grater (Ozon)');
  await expect(cell(page, peeler, 'warehouse')).toHaveText('Pushkino');
  await preview(page, [unknown]);
  await expect(cell(page, peeler, 'product')).toHaveText('Teapot');
  expect(errors).toEqual([]);
});

test('submit creates warehouse and product and links them', async ({ page }) => {
  const errors = watch(page);
  await signIn(page);
  await preview(page, [unknown]);
  await expect(cell(page, line(unknown, '2'), 'product')).toHaveText('Teapot');
  await tickOnly(page, [unknown]);
  await submit(page);
  expect(await pendingIds(page)).not.toContain(unknown);

  // Submit registered the grater and the Pushkino warehouse.
  await page.goto('/catalogues');
  await expect(page.locator('.catalogue-grid')).toContainText('Grater (Ozon)');
  await page.goto('/catalogues/warehouses');
  await expect(page.locator('.catalogue-grid')).toContainText('Pushkino');

  // A later sync reports U2, another peeler from Pushkino: both are linked now, so it names Teapot and Pushkino.
  await preview(page, [resold]);
  await expect(box(page, resold)).not.toBeChecked();
  await expect(cell(page, line(resold), 'product')).toHaveText('Teapot');
  await expect(cell(page, line(resold), 'warehouse')).toHaveText('Pushkino');
  expect(errors).toEqual([]);
});

test('trash, then re-sync, never brings the row back', async ({ page }) => {
  const errors = watch(page);
  await signIn(page);
  await preview(page, [supply]);
  await cell(page, line(supply), 'actions').getByRole('button', { name: 'Discard pending changes', exact: true }).click();
  await idle(page);
  await expect.poll(() => pendingIds(page)).not.toContain(supply);

  // The next sync reports M1's revision 2 and a new posting S2; once S2 is proposed, intake has seen M1 again.
  await preview(page, [later]);
  expect(await pendingIds(page)).not.toContain(supply);
  await expect(box(page, supply)).toHaveCount(0);
  expect(errors).toEqual([]);
});

test('negative balance warns but submits', async ({ page }) => {
  const errors = watch(page);
  await signIn(page);
  await preview(page, [sale]);
  const quantity = cell(page, line(sale), 'quantity');
  await expect(quantity).not.toHaveClass(/stock-finding/);
  // 3 kettles sold from Khorugvino, which has 1: ticked, the check warns, and Submit stays available.
  await tickOnly(page, [sale]);
  await expect(quantity).toHaveClass(/stock-finding-warning/);
  await expect(quantity).toHaveAttribute('title', /Stock would go below zero\./);
  await expect(grid(page).locator(`tr[data-row-id^="${sale}|"] .stock-finding-error`)).toHaveCount(0);
  await submit(page);
  expect(await pendingIds(page)).not.toContain(sale);
  // The warning stays readable after saving, said as saved, not as a refusal.
  const notice = page.locator('.operations-workbench .stock-notice');
  await expect(notice).toHaveText(/^Saved\. Stock would go below zero\..* UTC\.$/);
  await expect(notice).toHaveAttribute('role', 'status');
  // The accepted sale is a record on the Operations page, with its source badge.
  await expect.poll(() => workbench(page).evaluate((node, id) => node.model.rows.some(row => row.groupId === id), sale)).toBe(true);
  const record = await workbench(page).evaluate((node, id) => node.model.rows.find(row => row.groupId === id).id, sale);
  await expect(cell(page, record, 'source')).toHaveText('Ozon · Browser shop');
  await expect(cell(page, record, 'quantity')).toHaveText('3');
  expect(errors).toEqual([]);
});

test('a missing source warehouse marks the from row', async ({ page }) => {
  const errors = watch(page);
  await signIn(page);
  await preview(page, [sourceless]);
  const from = line(sourceless);
  await expect(cell(page, from, 'warehouse')).toHaveClass(/stock-finding-missing/);
  await expect(cell(page, `${from}|in`, 'warehouse')).toHaveText('Tver');
  await expect(cell(page, `${from}|in`, 'warehouse')).not.toHaveClass(/stock-finding-missing/);
  // Ticked, the check's problem marks the from row's warehouse only.
  await box(page, sourceless).check();
  await expect(cell(page, from, 'warehouse')).toHaveClass(/stock-finding-error/);
  await expect(cell(page, `${from}|in`, 'warehouse')).not.toHaveClass(/stock-finding-error/);
  await expect(cell(page, from, 'quantity')).not.toHaveClass(/stock-finding-error/);
  await box(page, sourceless).uncheck();
  expect(errors).toEqual([]);
});

test('detected move is a transfer row', async ({ page }) => {
  const errors = watch(page);
  await signIn(page);
  await preview(page, [move]);
  const out = await workbench(page).evaluate((node, id) => node.model.rows.find(row => row.groupId === id && row.line).id, move);
  await expect(box(page, move)).not.toBeChecked();
  await expect(cell(page, out, 'kind')).toHaveText('Transfer');
  await expect(cell(page, out, 'product')).toHaveText('Sieve');
  await expect(cell(page, out, 'warehouse')).toHaveText('Hub A');
  await expect(cell(page, out, 'quantity')).toHaveText('−5');
  await expect(cell(page, `${out}|in`, 'warehouse')).toHaveText('Hub B');
  await expect(cell(page, `${out}|in`, 'quantity')).toHaveText('+5');
  await expect(cell(page, out, 'source')).toHaveText('Ozon · Browser shop');
  await expect(cell(page, out, 'source')).toHaveAttribute('title', /2026-11-19T10:00:00Z/);
  expect(errors).toEqual([]);
});
