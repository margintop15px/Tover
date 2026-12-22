import { expect, test } from '@playwright/test';
import { signIn } from './auth.fixture.mjs';

// Board chapters 18–25: record operations on the operations page, preview, submit, see stock change.

async function registerCatalogueRecord(page, path, name) {
  await page.goto(path);
  const grid = page.locator('.catalogue-grid');
  await expect.poll(() => grid.evaluate(node => Boolean(node.worksheet))).toBe(true);
  await page.getByRole('button', { name: 'Add row', exact: true }).click();
  const id = await page.locator('catalogue-workbench').evaluate(node => node.drafts[0].id);
  const input = grid.locator(`td[data-entry-id="${id}"][data-path="name"] .inventory-cell-editor > input`);
  await expect(async () => {
    if (!(await input.isVisible())) await grid.evaluate((node, id) => node.focusField(id, 'name'), id);
    await expect(input).toBeVisible({ timeout: 250 });
  }).toPass({ timeout: 5000 });
  await input.fill(name); await input.press('Enter');
  await page.locator('.catalogue-save-new').click();
  await expect(page.locator('.catalogue-save-new')).toBeHidden();
  await expect(grid).toContainText(name);
}

const shot = (page, name) => process.env.STOCK_SHOTS && page.screenshot({ path: `${process.env.STOCK_SHOTS}/${name}.png`, fullPage: true });

// A page shows its table as loaded: idle until a later table read has answered.
const idle = (page, tag) => expect.poll(() => page.locator(tag).evaluate(node => !node.pending && node.queued.size === 0
  && (!node.tableRequest || node.handled?.has(node.tableRequest)))).toBe(true);

async function editor(grid, id, path, selector) {
  const control = grid.locator(`td[data-entry-id="${id}"][data-path="${path}"] ${selector}`);
  await expect(async () => {
    if (!(await control.isVisible())) await grid.evaluate((node, { id, path }) => node.focusField(id, path), { id, path });
    await expect(control).toBeVisible({ timeout: 250 });
  }).toPass({ timeout: 5000 });
  return control;
}

async function type(page, id, path, value) {
  const input = await editor(page.locator('#operations-grid'), id, path, '.inventory-cell-editor > input');
  await input.fill(value); await input.press('Enter');
  await idle(page, 'operations-workbench');
}

async function choose(page, id, path, label, selector = '.inventory-cell-editor > select') {
  const select = await editor(page.locator('#operations-grid'), id, path, selector);
  if (selector !== '.inventory-cell-editor > select') await expect(select.locator('option').filter({ hasText: label })).toHaveCount(1);
  await select.selectOption({ label });
  if (selector === '.inventory-cell-editor > select') await select.press('Enter');
  await idle(page, 'operations-workbench');
}

// A transfer's «Склад» cell holds both sides: one select each, saved together.
async function route(page, id, from, to) {
  const selects = (await editor(page.locator('#operations-grid'), id, 'route', '.inventory-route-editor')).locator('select');
  await selects.nth(0).selectOption({ label: from });
  await selects.nth(1).selectOption({ label: to });
  await selects.nth(1).press('Enter');
  await idle(page, 'operations-workbench');
}

async function addOperation(page, kind) {
  const grid = page.locator('#operations-grid');
  const before = await grid.evaluate(node => node.model.pending.map(entry => entry['entry-id']));
  await page.locator('.operations-add').selectOption(kind);
  await idle(page, 'operations-workbench');
  const entry = await grid.evaluate((node, before) => node.model.pending.find(entry => !before.includes(entry['entry-id']))['entry-id'], before);
  const line = await grid.evaluate((node, entry) => node.model.rows.find(row => row.groupId === entry).id, entry);
  return { group: `${entry}|`, line };
}

// Preview opens with nothing ticked: tick the member's own rows, as Submit took them before round 2.
async function tickMembers(page) {
  for (const box of await page.locator('#operations-grid input[data-review-entry]').all()) {
    if (!/^(import|move|correction):/.test(await box.getAttribute('data-review-entry'))) await box.check();
  }
}

async function submit(page) {
  await tickMembers(page);
  await expect(page.locator('.stock-submit')).toBeEnabled();
  await page.locator('.stock-submit').click();
  await expect(page.locator('.stock-pending-filter')).toHaveAttribute('aria-pressed', 'false');
  await idle(page, 'operations-workbench');
}

test('record a purchase and a sale, preview, submit, and see stock change', async ({ page }) => {
  const errors = []; page.on('pageerror', error => errors.push(error.message));
  page.on('dialog', dialog => dialog.accept());
  await signIn(page);
  const suffix = Date.now();
  await registerCatalogueRecord(page, '/catalogues/warehouses', `Main ${suffix}`);
  await registerCatalogueRecord(page, '/catalogues/warehouses', `Back ${suffix}`);
  await registerCatalogueRecord(page, '/catalogues', `T-shirt ${suffix}`);
  await registerCatalogueRecord(page, '/catalogues/suppliers', `Textiles ${suffix}`);
  await registerCatalogueRecord(page, '/catalogues/stores', `Web shop ${suffix}`);

  // Opening stock: 5 at 100.00, through the stock page.
  await page.goto('/');
  const stock = page.locator('#stock-grid');
  await expect.poll(() => stock.evaluate(node => Boolean(node.worksheet))).toBe(true);
  await page.locator('.stock-search-input').fill(`T-shirt ${suffix}`);
  await expect(page.locator('.stock-option-product')).toHaveCount(1);
  await page.locator('.stock-search-input').press('Enter');
  const productId = await page.locator('stock-workbench').evaluate(node => node.scope.productId);
  const warehouse = await stock.evaluate((node, name) => node.model.columns.find(column => column.label === name).key, `Main ${suffix}`);
  const stockCell = async (rowId, column, value) => {
    const input = await editor(stock, rowId, column, '.inventory-cell-editor > input');
    await input.fill(value); await input.press('Enter');
    await expect.poll(() => page.locator('stock-workbench').evaluate(node => !node.pending && node.queued.size === 0)).toBe(true);
  };
  await stockCell(`new-row:${productId}`, 'item', 'M');
  await stockCell(`new-row:${productId}`, warehouse, '5');
  await stockCell(`new:${productId}:M`, 'unit-cost', '100');
  const unit = await editor(stock, `new:${productId}:M`, 'unit', '.inventory-cell-editor > select');
  await unit.selectOption({ label: 'pcs' }); await unit.press('Enter');
  await expect.poll(() => page.locator('stock-workbench').evaluate(node => !node.pending && node.queued.size === 0)).toBe(true);
  // The opening takes its own time, before the operations below.
  const opened = new Date(Date.now() - 2 * 86_400_000);
  const pad = value => String(value).padStart(2, '0');
  await stockCell(`new:${productId}:M`, 'occurred-at', `${opened.getFullYear()}-${pad(opened.getMonth() + 1)}-${pad(opened.getDate())}T10:00`);
  await page.locator('#stock-grid input.inventory-select-all').check();
  await page.locator('.stock-submit').click();
  await expect(page.locator('.stock-pending-filter')).toHaveAttribute('aria-pressed', 'false');

  // Purchase 5 at 200.00 from the supplier; the warehouse is prefilled from the item's only stock.
  await page.getByRole('link', { name: 'Operations' }).click();
  const grid = page.locator('#operations-grid');
  await expect.poll(() => grid.evaluate(node => Boolean(node.worksheet))).toBe(true);
  const purchase = await addOperation(page, 'purchase');
  await choose(page, purchase.group, 'supplier', `Textiles ${suffix}`, '.inventory-goods-choice');
  await choose(page, purchase.line, 'item', `T-shirt ${suffix} / M`, '.inventory-goods-choice');
  await expect(grid.locator(`td[data-entry-id="${purchase.line}"][data-path="warehouse"]`)).toHaveText(`Main ${suffix}`);
  await type(page, purchase.line, 'quantity', '5');
  await type(page, purchase.line, 'price', '200');
  await shot(page, 'operations-1-purchase');
  await submit(page);
  await expect.poll(() => grid.evaluate(node => node.model.pending.length)).toBe(0);
  await expect(grid).toContainText(`Textiles ${suffix}`);

  // Sale of 3 from the store.
  const sale = await addOperation(page, 'sale');
  await choose(page, sale.group, 'store', `Web shop ${suffix}`);
  await choose(page, sale.line, 'item', `T-shirt ${suffix} / M`, '.inventory-goods-choice');
  await type(page, sale.line, 'quantity', '3');
  await type(page, sale.line, 'price', '250');
  await shot(page, 'operations-2-preview');
  // Outside Preview only accepted operations are listed: the pending sale waits in Preview.
  await page.locator('.stock-pending-filter').click();
  await idle(page, 'operations-workbench');
  expect(await grid.evaluate(node => node.model.rows.every(row => row.cells.every(cell => !cell.editor)))).toBe(true);
  await expect(grid.locator(`tr[data-row-id="${sale.line}"]`)).toHaveCount(0);
  await page.locator('.stock-pending-filter').click();
  await idle(page, 'operations-workbench');
  await submit(page);
  // Accepted, it is read-only outside Preview, in units or money.
  await page.locator('.stock-mode button[data-mode="money"]').click();
  await idle(page, 'operations-workbench');
  await expect(grid.locator('td[data-column-key="quantity"]', { hasText: '750.00' }).first()).toBeVisible();
  await page.locator('.stock-mode button[data-mode="units"]').click();
  await idle(page, 'operations-workbench');
  await shot(page, 'operations-3-accepted');
  await expect.poll(() => grid.evaluate(node => node.model.pending.length)).toBe(0);

  // Transfer 2 from Main to Back: one row whose «Склад» shows the route; the cost moves with the units.
  const transfer = await addOperation(page, 'transfer');
  await choose(page, transfer.line, 'item', `T-shirt ${suffix} / M`, '.inventory-goods-choice');
  await route(page, transfer.line, `Main ${suffix}`, `Back ${suffix}`);
  await type(page, transfer.line, 'quantity', '2');
  await expect(grid.locator(`tr[data-row-id="${transfer.line}"] td[data-column-key="warehouse"]`)).toHaveText(`Main ${suffix} → Back ${suffix}`);
  await expect(grid.locator(`tr[data-row-id="${transfer.line}|in"]`)).toHaveCount(0);
  await expect(grid.locator(`tr[data-row-id="${transfer.line}"] td[data-column-key="quantity"]`)).toHaveText('2');
  await shot(page, 'operations-5-transfer');
  await submit(page);
  await expect.poll(() => grid.evaluate(node => node.model.pending.length)).toBe(0);

  // A payment made to the supplier: one row, no stock effect.
  const payment = await addOperation(page, 'payment');
  await choose(page, payment.group, 'direction', 'Payment made');
  await choose(page, payment.group, 'supplier', `Textiles ${suffix}`);
  await type(page, payment.group, 'amount', '1000');
  await submit(page);
  await expect.poll(() => grid.evaluate(node => node.model.pending.length)).toBe(0);
  await expect(grid).toContainText('Payment made');

  // Stock: 5 + 5 − 3 = 7, valued 7 × 150.00.
  await page.getByRole('link', { name: 'Stock' }).click();
  await expect.poll(() => stock.evaluate(node => Boolean(node.worksheet))).toBe(true);
  await page.locator('.stock-search-input').fill(`T-shirt ${suffix}`);
  await expect(page.locator('.stock-option-product')).toHaveCount(1);
  await page.locator('.stock-search-input').press('Escape');
  await page.locator('.stock-mode button[data-mode="money"]').click();
  await expect.poll(() => stock.evaluate((node, name) => node.model.rows.some(row => row.cells.some(cell => cell.value === '1050.00')), warehouse)).toBe(true);
  expect(await stock.evaluate(node => node.model.rows.some(row => row.cells.some(cell => cell.value === '300.00')))).toBe(true);
  expect(errors).toEqual([]);
});


test('smart input: add a purchase with Done, keep it across a reload, cancel with Escape', async ({ page }) => {
  const errors = []; page.on('pageerror', error => errors.push(error.message));
  await signIn(page);
  const suffix = Date.now();
  await registerCatalogueRecord(page, '/catalogues/suppliers', `Cotton ${suffix}`);

  // From the stock search, "add" opens the operations page with the addition started.
  await page.goto('/');
  await page.locator('.stock-search-input').fill('add');
  await page.locator('.stock-entry-option').filter({ hasText: 'Purchase' }).first().click();
  await expect(page).toHaveURL(/\/operations$/);
  const smart = page.locator('smart-entry');
  const input = smart.locator('.stock-entry-input');
  const chip = key => smart.locator(`.stock-entry-chip[data-key="${key}"]`);
  const option = text => smart.locator('.stock-entry-option').filter({ hasText: text });
  const fill = async (field, value) => {
    await input.fill(field);
    await option(field).first().click();
    await expect(smart.locator('.stock-entry-field')).toHaveText(`${field}:`);
    await input.fill(value);
    await input.press('Enter');
  };
  await expect(input).toBeVisible();
  await fill('Supplier', `Cotton ${suffix}`);
  await expect(chip('supplier')).toContainText(`Cotton ${suffix}`);
  await fill('Stock item', `Tote ${suffix}`);
  // A quantity must be a whole number of 1 or more.
  await fill('Quantity', '0');
  await expect(smart.locator('.stock-entry-feedback')).toBeVisible();
  await input.fill('4');
  await expect(smart.locator('.stock-entry-option').first()).toContainText('Done');
  await input.press('Enter');
  await page.reload();
  await expect(chip('lines/0/quantity')).toContainText('4');
  await shot(page, 'operations-4-smart');
  // It is kept for this member only: the same browser under another account starts empty.
  const asMember = id => page.locator('operations-workbench').evaluate((node, id) => {
    const key = node.additionKey, own = node.dataset.userId;
    node.dataset.userId = id ?? own;
    const kept = localStorage.getItem(`tover.inventory.${node.additionKey}`);
    node.dataset.userId = own;
    return { key, kept };
  }, id);
  expect((await asMember(null)).key).toMatch(/^addition\.[0-9a-f-]{36}\./);
  expect((await asMember(null)).kept).toContain('lines');
  expect((await asMember('00000000-0000-0000-0000-00000000ffff')).kept).toBeNull();
  const grid = page.locator('#operations-grid');
  const before = await grid.evaluate(node => node.model.rows.length && node.closest('operations-workbench').model.pending.length);
  const pending = () => page.locator('operations-workbench').evaluate(node => node.model.pending.length);
  await input.press('Control+Enter');
  await expect(smart.locator('.stock-entry-chip')).toHaveCount(0);
  await expect.poll(pending).toBe(before + 1);
  // Done opens the new operation in Preview.
  await expect(page.locator('.stock-pending-filter')).toHaveAttribute('aria-pressed', 'true');
  await expect(grid).toContainText(`Tote ${suffix}`);
  await expect(grid).toContainText(`Cotton ${suffix}`);

  // A write-off needs a reason before Done, and an existing item.
  await input.fill('add write'); await input.press('Enter');
  await expect(smart.locator('.stock-entry-chip').first()).toContainText('Write-off');
  await fill('Stock item', `Missing ${suffix}`);
  await expect(smart.locator('.stock-entry-feedback')).toBeVisible();
  await smart.locator('.stock-entry-cancel').click();
  await expect(smart.locator('.stock-entry-chip')).toHaveCount(0);

  // Cancel: Escape on an empty input drops the addition only.
  await input.fill('add s'); await input.press('Enter');
  await expect(smart.locator('.stock-entry-chip').first()).toContainText('Sale');
  await input.press('Escape');
  await expect(smart.locator('.stock-entry-chip')).toHaveCount(0);
  await page.reload();
  expect(await pending()).toBe(before + 1);

  // Typing filters the table; the filter shows below the input and can be removed. The purchase waits in Preview.
  await page.locator('.stock-pending-filter').click();
  await idle(page, 'operations-workbench');
  await input.fill('Supplier'); await option('Supplier').first().click();
  await input.fill(`Cotton ${suffix}`); await input.press('Enter');
  await idle(page, 'operations-workbench');
  expect(await page.locator('operations-workbench').evaluate(node => new Set(node.model.rows.map(row => row.groupId)).size)).toBe(1);
  await page.locator('.smart-filters .stock-entry-chip-remove').click();
  await idle(page, 'operations-workbench');
  await expect(page.locator('.smart-filters')).toBeHidden();

  // Columns can be hidden; the choice survives a reload.
  await page.locator('.column-picker summary').click();
  await page.locator('.column-picker-list').getByLabel('Article').uncheck();
  await expect(grid.locator('thead td[data-column-key="article"]')).toHaveCount(0);
  await page.reload();
  await expect.poll(() => grid.evaluate(node => Boolean(node.worksheet))).toBe(true);
  await expect(grid.locator('thead td[data-column-key="article"]')).toHaveCount(0);
  await expect(grid.locator('thead td[data-column-key="item"]')).toHaveCount(1);

  // A layout saved before the date and the product became required still shows them, and the picture beside the product.
  await page.evaluate(() => {
    const key = 'tover.inventory.operations-layout', layout = JSON.parse(localStorage.getItem(key));
    localStorage.setItem(key, JSON.stringify({ ...layout, hidden: ['occurred-at', 'product', 'article'] }));
  });
  await page.reload();
  await expect.poll(() => grid.evaluate(node => Boolean(node.worksheet))).toBe(true);
  for (const key of ['occurred-at', 'thumb', 'product']) await expect(grid.locator(`thead td[data-column-key="${key}"]`)).toHaveCount(1);
  await expect(grid.locator('thead td[data-column-key="article"]')).toHaveCount(0);
  await page.locator('.column-picker summary').click();
  await expect(page.locator('.column-picker-list').getByLabel('Product', { exact: true })).toBeDisabled();
  expect(errors).toEqual([]);
});

test('production: "+" adds inputs and outputs in Preview', async ({ page }) => {
  await signIn(page);
  await page.goto('/operations');
  const grid = page.locator('#operations-grid');
  await expect.poll(() => grid.evaluate(node => Boolean(node.worksheet))).toBe(true);
  await page.locator('.stock-pending-filter').click();
  await idle(page, 'operations-workbench');
  const made = await addOperation(page, 'production');
  const entry = made.group.slice(0, -1);
  const output = `${entry}|${entry}-1`;
  const input = await editor(grid, output, 'item', '.inventory-cell-editor > input');
  await input.fill(`Pack ${Date.now()}`); await input.press('Enter');
  await idle(page, 'operations-workbench');
  await expect(grid.getByRole('button', { name: 'Add output', exact: true })).toHaveCount(1);
  await expect(grid).toContainText('Choose an input');
  const rows = () => grid.evaluate((node, entry) => node.model.rows.filter(row => row.groupId === entry).length, entry);
  const before = await rows();
  await grid.getByRole('button', { name: 'Add output', exact: true }).click();
  await idle(page, 'operations-workbench');
  await expect.poll(rows).toBe(before + 1);
  await shot(page, 'operations-6-production');
});

test('edit, copy and cancel an accepted operation', async ({ page }) => {
  const errors = []; page.on('pageerror', error => errors.push(error.message));
  page.on('dialog', dialog => dialog.accept());
  await signIn(page);
  const suffix = Date.now();
  await registerCatalogueRecord(page, '/catalogues/warehouses', `Depot ${suffix}`);
  await registerCatalogueRecord(page, '/catalogues', `Mug ${suffix}`);

  // Opening stock: 1 at 100.00, through the stock page.
  await page.goto('/');
  const stock = page.locator('#stock-grid');
  await expect.poll(() => stock.evaluate(node => Boolean(node.worksheet))).toBe(true);
  await page.locator('.stock-search-input').fill(`Mug ${suffix}`);
  await expect(page.locator('.stock-option-product')).toHaveCount(1);
  await page.locator('.stock-search-input').press('Enter');
  const productId = await page.locator('stock-workbench').evaluate(node => node.scope.productId);
  const warehouse = await stock.evaluate((node, name) => node.model.columns.find(column => column.label === name).key, `Depot ${suffix}`);
  const stockCell = async (rowId, column, value) => {
    const input = await editor(stock, rowId, column, '.inventory-cell-editor > input');
    await input.fill(value); await input.press('Enter');
    await expect.poll(() => page.locator('stock-workbench').evaluate(node => !node.pending && node.queued.size === 0)).toBe(true);
  };
  await stockCell(`new-row:${productId}`, 'item', 'M');
  await stockCell(`new-row:${productId}`, warehouse, '1');
  await stockCell(`new:${productId}:M`, 'unit-cost', '100');
  const unit = await editor(stock, `new:${productId}:M`, 'unit', '.inventory-cell-editor > select');
  await unit.selectOption({ label: 'pcs' }); await unit.press('Enter');
  await expect.poll(() => page.locator('stock-workbench').evaluate(node => !node.pending && node.queued.size === 0)).toBe(true);
  // The opening takes its own time, before the operations below.
  const opened = new Date(Date.now() - 2 * 86_400_000);
  const pad = value => String(value).padStart(2, '0');
  await stockCell(`new:${productId}:M`, 'occurred-at', `${opened.getFullYear()}-${pad(opened.getMonth() + 1)}-${pad(opened.getDate())}T10:00`);
  await page.locator('#stock-grid input.inventory-select-all').check();
  await page.locator('.stock-submit').click();
  await expect(page.locator('.stock-pending-filter')).toHaveAttribute('aria-pressed', 'false');

  await page.goto('/operations');
  const grid = page.locator('#operations-grid');
  await expect.poll(() => grid.evaluate(node => Boolean(node.worksheet))).toBe(true);
  const rowsOf = entry => grid.evaluate((node, entry) => node.model.rows.filter(row => row.entry === entry).map(row => row.id), entry);
  const pendingEntries = () => page.locator('operations-workbench').evaluate(node => node.model.pending.map(entry => entry['entry-id']));
  const cell = (row, key) => grid.locator(`tr[data-row-id="${row}"] td[data-column-key="${key}"]`);
  // Leaves what other tests left pending out of the submission.
  const submitOnly = async entries => {
    for (const id of (await pendingEntries()).filter(id => !entries.includes(id))) await grid.locator(`input[data-review-entry="${id}"]`).uncheck();
    for (const id of entries) await grid.locator(`input[data-review-entry="${id}"]`).check();
    await page.locator('.stock-submit').click();
    await expect(page.locator('.stock-pending-filter')).toHaveAttribute('aria-pressed', 'false');
    await idle(page, 'operations-workbench');
    await expect.poll(async () => (await pendingEntries()).filter(id => entries.includes(id))).toEqual([]);
  };
  const newEntry = async action => {
    const before = await pendingEntries();
    const added = async () => (await pendingEntries()).filter(id => !before.includes(id));
    await action();
    await expect.poll(async () => (await added()).length).toBe(1);
    await idle(page, 'operations-workbench');
    return (await added())[0];
  };
  const press = (row, name) => grid.locator(`tr[data-row-id="${row}"]`).getByRole('button', { name, exact: true }).click();
  const acceptedRow = id => grid.evaluate((node, id) => node.model.rows.find(row => row.groupId === id).id, id);

  const quantity = row => cell(row, 'quantity');

  // A purchase of 10 at 60.00.
  const { group: g, line } = await addOperation(page, 'purchase');
  const purchase = g.slice(0, -1);
  const supplier = await editor(grid, g, 'supplier', '.inventory-cell-editor > input');
  await supplier.fill(`Acme ${suffix}`); await supplier.press('Enter');
  await idle(page, 'operations-workbench');
  await choose(page, line, 'item', `Mug ${suffix} / M`, '.inventory-goods-choice');
  await type(page, line, 'quantity', '10');
  await type(page, line, 'price', '60');
  await expect(cell(line, 'warehouse')).toHaveText(`Depot ${suffix}`);
  await submitOnly([purchase]);
  const row = `${purchase}|${purchase}#1-0`;

  // 26: Edit opens the accepted operation in Preview; the first changed cell makes a pending revision, a second edit lands in it.
  const edit = async () => { await press(await acceptedRow(purchase), 'Edit'); await idle(page, 'operations-workbench'); };
  await edit();
  // One row per line; its "+" adds another.
  expect(await grid.evaluate((node, id) => node.model.rows.filter(row => row.groupId === id).length, purchase)).toBe(1);
  await expect(cell(row, 'actions').getByRole('button', { name: 'Add line', exact: true })).toHaveCount(1);
  expect(await page.locator('operations-workbench').evaluate(node => node.model.pending.filter(entry => entry['entry-id'] === node.scope.editing[0]).length)).toBe(0);
  const revision = await newEntry(() => type(page, row, 'quantity', '8'));
  await expect(quantity(row)).toHaveText('10 → 8');
  await type(page, row, 'price', '55');
  await expect(cell(row, 'price')).toContainText('→ 55');
  expect((await rowsOf(revision))[0]).toBe(row);
  await shot(page, 'operations-6-amended');

  // Discarding it restores the accepted values; editing again makes a new one.
  await press(row, 'Discard pending changes');
  await expect(quantity(row)).toHaveText('10');
  await idle(page, 'operations-workbench');
  const again = await newEntry(() => type(page, row, 'quantity', '8'));
  // Outside Preview the change shows in the operation's place, read-only.
  await page.locator('.stock-pending-filter').click();
  await idle(page, 'operations-workbench');
  await expect(quantity(row)).toHaveText('10 → 8');
  expect(await grid.evaluate(node => node.model.rows.every(row => row.cells.every(cell => !cell.editor)))).toBe(true);
  await edit();
  await submitOnly([again]);
  const amended = await acceptedRow(purchase);
  await expect(quantity(amended)).toHaveText('8');
  await press(amended, 'Revisions');
  await expect(page.locator('#history-panel tbody tr')).toHaveCount(2);
  await expect(page.locator('#history-panel')).toContainText('+10 × 60.00');
  await shot(page, 'operations-7-revisions');
  await press(amended, 'Revisions');
  await expect(grid.locator('.jss_worksheet #history-panel')).toHaveCount(0);

  // 28: a copy opens in Preview as a new pending operation, right below its source.
  const copy = await newEntry(() => press(amended, 'Copy'));
  await expect(page.locator('.stock-pending-filter')).toHaveAttribute('aria-pressed', 'true');
  const copied = (await rowsOf(copy))[0];
  await expect(quantity(copied)).toHaveText('8');
  await type(page, copied, 'quantity', '3');
  const order = await grid.evaluate(node => [...new Set(node.model.rows.map(row => row.groupId))]);
  // Preview lists the source only while it is being edited, so the copy comes first.
  expect(order.indexOf(purchase)).toBe(-1);
  expect(order[0]).toBe(copy);
  await submitOnly([copy]);

  // 27: Cancel opens the operation struck through in Preview; after Submit only Revisions and Copy remain.
  if (await page.locator('.stock-pending-filter').getAttribute('aria-pressed') === 'true') await page.locator('.stock-pending-filter').click();
  await expect(page.locator('.stock-pending-filter')).toHaveAttribute('aria-pressed', 'false');
  await idle(page, 'operations-workbench');
  const cancellation = await newEntry(async () => press(await acceptedRow(purchase), 'Cancel operation'));
  const struck = (await rowsOf(cancellation))[0];
  await expect(cell(struck, 'kind')).toContainText('(will be cancelled)');
  await type(page, `${purchase}|`, 'reason', 'Entered twice');
  await shot(page, 'operations-8-cancelling');
  await submitOnly([cancellation]);
  expect(await grid.evaluate((node, id) => node.model.rows.find(row => row.groupId === id).cells.flatMap(cell => cell.actions || []).map(action => action.label), purchase))
    .toEqual(['Revisions', 'Copy']);
  await shot(page, 'operations-9-cancelled');

  // The stock counts the opening and the copy.
  await page.goto('/');
  await expect.poll(() => stock.evaluate(node => Boolean(node.worksheet))).toBe(true);
  await page.locator('.stock-search-input').fill(`Mug ${suffix}`);
  await expect(page.locator('.stock-option-product')).toHaveCount(1);
  await page.locator('.stock-search-input').press('Enter');
  await expect.poll(() => stock.evaluate((node, key) => node.model.rows.map(row => String(row.cells[node.model.columns.findIndex(column => column.key === key)]?.value)), warehouse)).toContain('4');
  expect(errors).toEqual([]);
});

// Marketplace 7 · Unified preview: a connector's entries (import:, move:, correction:) start unchecked in Preview, a
// member's start checked; ticking rows checks them, and their problems and warnings mark the rows. The stock suite has
// no connection, so the imported sale is saved here under an `import:` id, as intake would; marketplace.spec.mjs runs
// the same journey on synced operations its own server seeds.
async function importedSale(page, id) {
  await page.locator('operations-workbench').evaluate((node, id) => node.edit({ entry: id, revision: 0, kind: 'sale', field: 'create',
    value: new Date().toISOString().replace(/\.\d+Z$/, 'Z'), target: null }), id);
  await idle(page, 'operations-workbench');
  await expect.poll(() => page.locator('operations-workbench').evaluate((node, id) => node.model.pending.some(entry => entry['entry-id'] === id), id)).toBe(true);
}

async function discardAll(page, ids) {
  for (const id of ids) {
    await page.locator('operations-workbench').evaluate((node, id) => {
      const entry = node.model.pending.find(candidate => candidate['entry-id'] === id);
      if (entry) node.discard({ id, revision: Math.max(entry.revision, node.revisions.get(id) ?? 0) });
    }, id);
    await idle(page, 'operations-workbench');
  }
}

test('preview opens with nothing ticked, and select all ticks every row', async ({ page }) => {
  page.on('dialog', dialog => dialog.accept());
  await signIn(page);
  await page.goto('/operations');
  const grid = page.locator('#operations-grid');
  await expect.poll(() => grid.evaluate(node => Boolean(node.worksheet))).toBe(true);
  const member = (await addOperation(page, 'purchase')).group.slice(0, -1);
  const imported = `import:browser-test:fbs-posting:U${Date.now()}`;
  await importedSale(page, imported);
  await expect(grid.locator(`input[data-review-entry="${imported}"]`)).not.toBeChecked();
  await expect(grid.locator(`input[data-review-entry="${member}"]`)).not.toBeChecked();
  const all = grid.locator('input.inventory-select-all');
  await expect(all).not.toBeChecked();
  await grid.locator(`input[data-review-entry="${member}"]`).check();
  await expect.poll(() => all.evaluate(node => node.indeterminate)).toBe(true);
  await all.check();
  for (const box of await grid.locator('input[data-review-entry]').all()) await expect(box).toBeChecked();
  await all.uncheck();
  for (const box of await grid.locator('input[data-review-entry]').all()) await expect(box).not.toBeChecked();
  // Review fix: select all also ticks the rows outside the loaded window.
  const workbench = page.locator('operations-workbench');
  // The server cuts the windows; here the grid is given one-row windows of the same table.
  await workbench.evaluate(node => {
    node.serverWindow = node.shownWindow;
    node.shownWindow = (window, queryId) => {
      const model = node.serverWindow(window, queryId);
      return { ...model, rows: model.rows.slice(0, 1), merges: [], viewport: { ...model.viewport, end: model.viewport.start + 1 } };
    };
    node.presentModel(0);
  });
  await expect.poll(() => grid.evaluate(node => node.model.viewport.end - node.model.viewport.start)).toBe(1);
  // The window now holds fewer operations than Preview lists (other tests may leave theirs pending too).
  await expect.poll(() => grid.evaluate(node => new Set(node.model.rows.map(row => row.entry).filter(Boolean)).size < node.model.selectable.length)).toBe(true);
  await all.check();
  await expect.poll(() => workbench.evaluate((node, ids) => ids.every(id => (node.selected ?? []).includes(id)), [member, imported])).toBe(true);
  await all.uncheck();
  await expect.poll(() => workbench.evaluate((node, ids) => ids.some(id => (node.selected ?? []).includes(id)), [member, imported])).toBe(false);
  await workbench.evaluate(node => { node.shownWindow = node.serverWindow; node.refreshTable(); });
  await idle(page, 'operations-workbench');
  // Leaving and entering Preview again starts over the same way.
  await grid.locator(`input[data-review-entry="${member}"]`).check();
  await page.locator('.stock-pending-filter').click();
  await idle(page, 'operations-workbench');
  // Outside Preview only accepted operations are listed; the eye button counts what waits in Preview.
  await expect.poll(() => grid.evaluate((node, ids) => node.model.rows.filter(row => ids.includes(row.groupId)).length, [member, imported])).toBe(0);
  await expect.poll(async () => Number(await page.locator('.stock-pending-filter').getAttribute('data-count'))).toBeGreaterThanOrEqual(2);
  await page.locator('.stock-pending-filter').click();
  await idle(page, 'operations-workbench');
  await expect(grid.locator(`input[data-review-entry="${imported}"]`)).not.toBeChecked();
  await expect(grid.locator(`input[data-review-entry="${member}"]`)).not.toBeChecked();
  await discardAll(page, [imported, member]);
});

test('ticking a row shows its problems', async ({ page }) => {
  const errors = []; page.on('pageerror', error => errors.push(error.message));
  page.on('dialog', dialog => dialog.accept());
  await signIn(page);
  const suffix = Date.now();
  await registerCatalogueRecord(page, '/catalogues/warehouses', `Shelf ${suffix}`);
  await registerCatalogueRecord(page, '/catalogues', `Kettle ${suffix}`);

  // Opening stock: 1, through the stock page.
  await page.goto('/');
  const stock = page.locator('#stock-grid');
  await expect.poll(() => stock.evaluate(node => Boolean(node.worksheet))).toBe(true);
  await page.locator('.stock-search-input').fill(`Kettle ${suffix}`);
  await expect(page.locator('.stock-option-product')).toHaveCount(1);
  await page.locator('.stock-search-input').press('Enter');
  const productId = await page.locator('stock-workbench').evaluate(node => node.scope.productId);
  const warehouse = await stock.evaluate((node, name) => node.model.columns.find(column => column.label === name).key, `Shelf ${suffix}`);
  const stockCell = async (rowId, column, value) => {
    const input = await editor(stock, rowId, column, '.inventory-cell-editor > input');
    await input.fill(value); await input.press('Enter');
    await expect.poll(() => page.locator('stock-workbench').evaluate(node => !node.pending && node.queued.size === 0)).toBe(true);
  };
  await stockCell(`new-row:${productId}`, 'item', 'L');
  await stockCell(`new-row:${productId}`, warehouse, '1');
  await stockCell(`new:${productId}:L`, 'unit-cost', '100');
  const unit = await editor(stock, `new:${productId}:L`, 'unit', '.inventory-cell-editor > select');
  await unit.selectOption({ label: 'pcs' }); await unit.press('Enter');
  await expect.poll(() => page.locator('stock-workbench').evaluate(node => !node.pending && node.queued.size === 0)).toBe(true);
  const opened = new Date(Date.now() - 2 * 86_400_000);
  const pad = value => String(value).padStart(2, '0');
  await stockCell(`new:${productId}:L`, 'occurred-at', `${opened.getFullYear()}-${pad(opened.getMonth() + 1)}-${pad(opened.getDate())}T10:00`);
  await page.locator('#stock-grid input.inventory-select-all').check();
  await page.locator('.stock-submit').click();
  await expect(page.locator('.stock-pending-filter')).toHaveAttribute('aria-pressed', 'false');

  // An imported sale of 3 of the 1 in stock, unchecked: nothing marks it.
  await page.goto('/operations');
  const grid = page.locator('#operations-grid');
  await expect.poll(() => grid.evaluate(node => Boolean(node.worksheet))).toBe(true);
  await page.locator('.stock-pending-filter').click();
  await idle(page, 'operations-workbench');
  const imported = `import:browser-test:fbs-posting:N${suffix}`;
  await importedSale(page, imported);
  const line = await grid.evaluate((node, id) => node.model.rows.find(row => row.entry === id).id, imported);
  await choose(page, line, 'item', `Kettle ${suffix} / L`, '.inventory-goods-choice');
  await choose(page, line, 'warehouse', `Shelf ${suffix}`);
  await type(page, line, 'quantity', '3');
  const quantity = grid.locator(`tr[data-row-id="${line}"] td[data-column-key="quantity"]`);
  await expect(quantity).not.toHaveClass(/stock-finding/);

  // Only the imported row ticked: the check warns on its quantity, and Submit stays available.
  const others = await page.locator('operations-workbench').evaluate(node => node.selected.filter(id => !id.startsWith('import:')));
  for (const id of others) await grid.locator(`input[data-review-entry="${id}"]`).uncheck();
  await grid.locator(`input[data-review-entry="${imported}"]`).check();
  await expect(quantity).toHaveClass(/stock-finding-warning/);
  await expect(quantity).toHaveAttribute('title', /Stock would go below zero\./);
  await expect(page.locator('.stock-submit')).toBeEnabled();
  // Unticked, the row shows no check.
  await grid.locator(`input[data-review-entry="${imported}"]`).uncheck();
  await expect(quantity).not.toHaveClass(/stock-finding/);
  await discardAll(page, [imported]);
  expect(errors).toEqual([]);
});

test('a check answer never disturbs the cell being typed', async ({ page }) => {
  const errors = []; page.on('pageerror', error => errors.push(error.message));
  page.on('dialog', dialog => dialog.accept());
  await signIn(page);
  await page.goto('/operations');
  const grid = page.locator('#operations-grid');
  await expect.poll(() => grid.evaluate(node => Boolean(node.worksheet))).toBe(true);
  const workbench = page.locator('operations-workbench');
  // The member ticks a purchase; each saved cell changes its revision, so the selection is checked again.
  const { group, line } = await addOperation(page, 'purchase');
  const entry = group.slice(0, -1);
  await grid.locator(`input[data-review-entry="${entry}"]`).check();
  const before = await workbench.evaluate(node => node.checks);
  const quantity = await editor(grid, line, 'quantity', '.inventory-cell-editor > input');
  await quantity.fill('2'); await quantity.press('Enter');
  // Typing starts in the next cell before the check is sent and answered.
  const price = await editor(grid, line, 'price', '.inventory-cell-editor > input');
  await price.pressSequentially('12');
  await expect.poll(() => workbench.evaluate((node, before) => node.checks > before && node.handled?.has(node.checkRequest), before), { timeout: 10_000 }).toBe(true);
  await page.waitForTimeout(300);
  await expect(price).toBeVisible();
  await expect(price).toHaveValue('12');
  await price.press('Enter');
  await idle(page, 'operations-workbench');
  await expect(grid.locator(`td[data-entry-id="${line}"][data-path="price"]`)).toHaveText('12');
  // A check that cannot be read, or whose request fails, stays silent and is sent again on the next change.
  expect(await workbench.evaluate(node => {
    node.checkKey = 'seen'; node.checkRequest = 'check-unread'; node.checkResponse = { requestId: 'check-unread', review: null };
    const unread = [node.checkKey, node.notice.textContent];
    node.checkKey = 'seen'; node.requestFailed('check');
    return [...unread, node.checkKey, node.notice.textContent];
  })).toEqual([null, '', null, '']);
  await discardAll(page, [entry]);
  expect(errors).toEqual([]);
});

test('editing keeps row order', async ({ page }) => {
  page.on('dialog', dialog => dialog.accept());
  await signIn(page);
  await page.goto('/operations');
  const grid = page.locator('#operations-grid');
  await expect.poll(() => grid.evaluate(node => Boolean(node.worksheet))).toBe(true);
  await page.locator('.stock-pending-filter').click();
  await idle(page, 'operations-workbench');
  const mine = [];
  for (let n = 0; n < 3; n++) mine.push((await addOperation(page, 'purchase')).group.slice(0, -1));
  const order = () => grid.evaluate((node, mine) => [...new Set(node.model.rows.map(row => row.groupId))].filter(id => mine.includes(id)), mine);
  const before = await order();
  expect(before).toHaveLength(3);
  // The second row's date would sort it first; while editing, it stays second.
  await type(page, `${before[1]}|`, 'occurred-at', '2000-01-02T10:00');
  await expect.poll(() => grid.evaluate((node, id) => node.model.pending.find(entry => entry['entry-id'] === id)?.revision, before[1])).toBeGreaterThan(1);
  expect(await order()).toEqual(before);
  // Leaving and entering Preview again takes the server's order.
  await page.locator('.stock-pending-filter').click();
  await idle(page, 'operations-workbench');
  await page.locator('.stock-pending-filter').click();
  await idle(page, 'operations-workbench');
  expect((await order())[0]).toBe(before[1]);
  await discardAll(page, mine);
});

test('the table is read once per change: not when the live stream opens, once after a save', async ({ page }) => {
  page.on('dialog', dialog => dialog.accept());
  const tables = [];
  page.on('request', request => { if (/\/view\/tover\.inventory\.operations\.web\/table$/.test(new URL(request.url()).pathname)) tables.push(request.url()); });
  await signIn(page);
  await page.goto('/operations');
  const grid = page.locator('#operations-grid');
  const workbench = page.locator('operations-workbench');
  await expect.poll(() => grid.evaluate(node => Boolean(node.worksheet))).toBe(true);
  // The stream says on opening what changed last; the page already shows it.
  await expect.poll(() => workbench.evaluate(node => Boolean(node.lastChange))).toBe(true);
  await page.waitForTimeout(500);
  expect(tables).toEqual([]);
  await page.locator('.stock-pending-filter').click();
  await idle(page, 'operations-workbench');
  tables.length = 0;
  // A save reads the table once; its change, heard on the stream too, is already in it. (This server publishes
  // nothing, so the stream's signal is given here.)
  const { group } = await addOperation(page, 'purchase');
  expect(tables).toHaveLength(1);
  await workbench.evaluate(node => { node.changed = node.model.version; });
  await page.waitForTimeout(300);
  expect(tables).toHaveLength(1);
  // A change the table does not show yet reads it again, once.
  await workbench.evaluate(node => { const [epoch, count] = node.model.version.split(':'); node.changed = `${epoch}:${Number(count) + 1}`; });
  await idle(page, 'operations-workbench');
  await page.waitForTimeout(300);
  expect(tables).toHaveLength(2);
  // After a restart the count starts over: read once, not again and again.
  await workbench.evaluate(node => { node.changed = 'restarted:0'; });
  await idle(page, 'operations-workbench');
  await page.waitForTimeout(300);
  expect(tables).toHaveLength(3);
  await discardAll(page, [group.slice(0, -1)]);
});


test('the goods lookup says which kind of operation asks, from the table and the smart input', async ({ page }) => {
  await signIn(page);
  await page.goto('/operations');
  const workbench = page.locator('operations-workbench');
  await expect.poll(() => workbench.evaluate(node => Boolean(node.model))).toBe(true);
  await workbench.evaluate(node => { node.asked = []; node.addEventListener('operations-items', event => node.asked.push(event.detail)); });
  const kinds = () => workbench.evaluate(node => node.asked.splice(0).map(({ kind }) => kind));
  const input = page.locator('smart-entry .stock-entry-input');
  const answered = () => page.waitForResponse(response => `${decodeURIComponent(response.url())} ${response.request().postData() ?? ''}`.match(/"kind":\s*"defect"/) && response.ok(), { timeout: 10_000 });

  await input.fill('add def'); await input.press('Enter');
  await input.fill('Stock item');
  const smart = answered();
  await page.locator('.stock-entry-option').filter({ hasText: 'Stock item' }).first().click();
  await smart;
  expect(new Set(await kinds())).toEqual(new Set(['defect']));
  await page.locator('smart-entry .stock-entry-cancel').click();

  await page.locator('.operations-add').selectOption('defect');
  await idle(page, 'operations-workbench');
  const row = await workbench.evaluate(node => node.model.rows.find(row => row.cells.some(cell => cell.editor?.type === 'goods' && cell.target.kind === 'defect')).cells.find(cell => cell.editor?.type === 'goods').target.id);
  const grid = answered();
  await editor(page.locator('#operations-grid'), row, 'item', '.inventory-cell-editor select');
  await grid;
  expect(new Set(await kinds())).toEqual(new Set(['defect']));
  page.once('dialog', dialog => dialog.accept());
  await page.locator('#operations-grid button[aria-label*="Discard"]').last().click();
  await idle(page, 'operations-workbench');
});

// Board chapter 14 § Kind Opening.
test('an opening takes its date and cost, and a second one leads to the first', async ({ page }) => {
  const errors = []; page.on('pageerror', error => errors.push(error.message));
  page.on('dialog', dialog => dialog.accept());
  await signIn(page);
  const suffix = Date.now();
  await registerCatalogueRecord(page, '/catalogues/warehouses', `Cellar ${suffix}`);
  await registerCatalogueRecord(page, '/catalogues/warehouses', `Garage ${suffix}`);
  await page.goto('/operations');
  const grid = page.locator('#operations-grid');
  await expect.poll(() => grid.evaluate(node => Boolean(node.worksheet))).toBe(true);
  await expect(page.locator('.operations-add option[value="opening"]')).toHaveAttribute('title', /before you started tracking/);

  const shown = (row, key) => grid.locator(`tr[data-row-id="${row}"] td[data-column-key="${key}"]`);
  const goods = async (row, value) => {
    const input = await editor(grid, row, 'item', '.inventory-goods-editor input, .inventory-cell-editor > input');
    await input.fill(value); await input.press('Enter');
    await idle(page, 'operations-workbench');
  };
  const first = await addOperation(page, 'opening');
  await expect(grid.locator(`td[data-entry-id="${first.group}"][data-path="occurred-at"]`)).not.toHaveText('');
  await goods(first.line, `Jar ${suffix}`);
  await choose(page, first.line, 'warehouse', `Cellar ${suffix}`);
  await type(page, first.line, 'quantity', '5');
  await type(page, first.line, 'price', '100');
  // Other tests leave unfinished operations behind: only this one is submitted.
  const accepted = first.group.slice(0, -1);
  await grid.locator(`input[data-review-entry="${accepted}"]`).check();
  await page.locator('.stock-submit').click();
  await expect(page.locator('.stock-pending-filter')).toHaveAttribute('aria-pressed', 'false');
  await idle(page, 'operations-workbench');
  const actions = grid.locator(`tr[data-row-id^="${accepted}|"]`);
  await expect(actions.getByRole('button', { name: 'Edit', exact: true })).toHaveCount(1);
  await expect(actions.getByRole('button', { name: 'Cancel', exact: true })).toHaveCount(0);

  // Elsewhere the item's known cost is filled in; where an opening exists, the row says so and leads to it.
  const second = await addOperation(page, 'opening');
  // The lookup offers the item and a new item of its product: take the item.
  const choices = await editor(grid, second.line, 'item', '.inventory-goods-choice');
  const item = choices.locator('option').filter({ hasText: new RegExp(`^Jar ${suffix}$`) });
  await expect(item).toHaveCount(1);
  await choices.selectOption(await item.getAttribute('value'));
  await idle(page, 'operations-workbench');
  await expect(shown(second.line, 'price')).toHaveText('100');
  await choose(page, second.line, 'warehouse', `Garage ${suffix}`);
  await expect(grid.getByRole('button', { name: 'Correct the existing one' })).toHaveCount(0);
  await choose(page, second.line, 'warehouse', `Cellar ${suffix}`);
  await expect(shown(second.line, 'product')).toHaveClass(/stock-finding-error/);
  await shot(page, 'operations-6-second-opening');
  await grid.getByRole('button', { name: 'Correct the existing one' }).click();
  await idle(page, 'operations-workbench');
  await expect.poll(() => grid.evaluate((node, id) => node.model.rows.some(row => row.groupId === id && row.cells.some(cell => cell.editor?.type === 'integer' || cell.target?.amends)), accepted)).toBe(true);
  await discardAll(page, [second.group.slice(0, -1)]);
  expect(errors).toEqual([]);
});

// Board chapter 17 § Select the opening a sale needs.
test('a sale below zero offers the pending opening', async ({ page }) => {
  const errors = []; page.on('pageerror', error => errors.push(error.message));
  page.on('dialog', dialog => dialog.accept());
  await signIn(page);
  const suffix = Date.now();
  await registerCatalogueRecord(page, '/catalogues/warehouses', `Loft ${suffix}`);
  await page.goto('/operations');
  const grid = page.locator('#operations-grid');
  await expect.poll(() => grid.evaluate(node => Boolean(node.worksheet))).toBe(true);
  const fill = async (line, quantity) => {
    const input = await editor(grid, line, 'item', '.inventory-goods-editor input, .inventory-cell-editor > input');
    await input.fill(`Vase ${suffix}`); await input.press('Enter');
    await idle(page, 'operations-workbench');
    await choose(page, line, 'warehouse', `Loft ${suffix}`);
    await type(page, line, 'quantity', quantity);
  };
  const purchase = await addOperation(page, 'purchase');
  const supplier = await editor(grid, purchase.group, 'supplier', '.inventory-cell-editor > input');
  await supplier.fill(`Kiln ${suffix}`); await supplier.press('Enter');
  await idle(page, 'operations-workbench');
  await fill(purchase.line, '1');
  await type(page, purchase.line, 'price', '10');
  const only = async (...groups) => {
    for (const box of await grid.locator('input[data-review-entry]:checked').all()) await box.uncheck();
    for (const group of groups) await grid.locator(`input[data-review-entry="${group.slice(0, -1)}"]`).check();
  };
  await only(purchase.group);
  await page.locator('.stock-submit').click();
  await expect(page.locator('.stock-pending-filter')).toHaveAttribute('aria-pressed', 'false');
  await idle(page, 'operations-workbench');

  const item = async line => {
    const choices = await editor(grid, line, 'item', '.inventory-goods-choice');
    const option = choices.locator('option').filter({ hasText: new RegExp(`^Vase ${suffix}$`) });
    await expect(option).toHaveCount(1);
    await choices.selectOption(await option.getAttribute('value'));
    await idle(page, 'operations-workbench');
  };
  const opening = await addOperation(page, 'opening');
  await item(opening.line);
  await choose(page, opening.line, 'warehouse', `Loft ${suffix}`);
  await type(page, opening.line, 'quantity', '15');
  const sale = await addOperation(page, 'sale');
  await item(sale.line);
  await choose(page, sale.line, 'warehouse', `Loft ${suffix}`);
  await type(page, sale.line, 'quantity', '7');
  await only(sale.group);
  const quantity = grid.locator(`tr[data-row-id="${sale.line}"] td[data-column-key="quantity"]`);
  await expect(quantity).toHaveAttribute('title', /There is an opening that is not accepted yet\./);
  await shot(page, 'operations-7-sale-needs-opening');
  await quantity.getByRole('button', { name: 'Select it too' }).click();
  await expect(grid.locator(`input[data-review-entry="${opening.group.slice(0, -1)}"]`)).toBeChecked();
  await expect(quantity).not.toHaveClass(/stock-finding/);
  await discardAll(page, [opening.group.slice(0, -1), sale.group.slice(0, -1)]);
  expect(errors).toEqual([]);
});

// The page asks for its table on opening only then; a request sent before Datastar listens was lost.
test('a page opened in money mode or by a product link loads that table', async ({ page }) => {
  await signIn(page);
  for (const [path, tag] of [['/operations', 'operations-workbench'], ['/', 'stock-workbench']]) {
    await page.goto(path);
    await page.locator('.stock-mode button[data-mode="money"]').click();
    await idle(page, tag);
    await page.reload();
    await expect.poll(() => page.locator(tag).evaluate(node => [node.mode, node.handled?.has(node.tableRequest) ?? false]), tag).toEqual(['money', true]);
    await page.locator('.stock-mode button[data-mode="units"]').click();
    await idle(page, tag);
  }
  await page.goto('/?product=none&label=None');
  await expect.poll(() => page.locator('stock-workbench').evaluate(node => node.handled?.has(node.tableRequest) ?? false)).toBe(true);
});


test('scrolling reads one window at a time, then only the newest', async ({ page }) => {
  await signIn(page);
  await page.goto('/operations');
  const workbench = page.locator('operations-workbench');
  await expect.poll(() => page.locator('#operations-grid').evaluate(node => Boolean(node.worksheet))).toBe(true);
  await idle(page, 'operations-workbench');
  const sent = await workbench.evaluate(async node => {
    const emitted = [], emit = node.emit.bind(node);
    node.emit = (name, detail) => (name === 'operations-window' ? emitted.push(detail.requestId) : emit(name, detail));
    const queryId = node.queryId, far = node.window.viewport.totalRows + 1000;
    for (const n of [1, 2, 3]) node.answerWindow({ requestId: `scroll-${n}`, queryId, start: far + n, count: 10 });
    const before = [...emitted];
    node.windowResponse = { requestId: 'scroll-1', snapshot: node.model.snapshot };
    await new Promise(resolve => setTimeout(resolve, 0));
    node.emit = emit;
    return { before, after: emitted };
  });
  expect(sent).toEqual({ before: ['scroll-1'], after: ['scroll-1', 'scroll-3'] });
});
