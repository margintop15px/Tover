import { expect, test } from '@playwright/test';
import { readFileSync } from 'node:fs';
import { randomUUID } from 'node:crypto';

const messages = JSON.parse(readFileSync(new URL('../../resources/i18n/messages.json', import.meta.url), 'utf8'));
const formFor = (page, action) => page.locator(`form[action="/action/${action}"]`);
const disclosureFor = form => form.locator('xpath=ancestor::details');
const rowFor = (page, text) => page.locator('.management-table tbody tr').filter({ hasText: text });

async function login(page, email, locale) {
  await page.goto('/auth/login');
  const form = formFor(page, 'tover.identity.sign-in.web/sign-in');
  await form.locator('[name=email]').fill(email);
  await form.locator('[name=password]').fill('tover-development');
  await Promise.all([page.waitForNavigation(), form.locator('button[type=submit]').click()]);
  if (await page.locator('html').getAttribute('lang') !== locale) {
    await Promise.all([page.waitForNavigation(), page.locator(`.language-toggle[value="${locale}"]`).click()]);
  }
  await expect(page.locator('html')).toHaveAttribute('lang', locale);
}

async function open(page, workspace, t) {
  await page.goto('/workspace');
  await Promise.all([page.waitForURL(url => url.pathname === '/'),
    rowFor(page, workspace).getByRole('button', { name: t('Open'), exact: true }).click()]);
}

async function reveal(form) {
  const details = disclosureFor(form);
  if (!await details.evaluate(element => element.open)) await details.locator('summary').click();
  await expect(details).toHaveAttribute('open', '');
  return details;
}

async function assertTranslated(page, locale) {
  if (locale !== 'ru') return;
  const untranslated = await page.locator('.management-page').evaluate(root => {
    const strings = [];
    for (const element of [root, ...root.querySelectorAll('*')]) {
      if (!element.checkVisibility()) continue;
      for (const child of element.childNodes) {
        if (child.nodeType === Node.TEXT_NODE && child.textContent.trim()) strings.push(child.textContent.trim());
      }
    }
    return strings;
  });
  const english = new Set(Object.keys(messages.en).filter(key => messages.ru[key] !== messages.en[key]).map(key => messages.en[key]));
  expect(untranslated.filter(text => english.has(text))).toEqual([]);
}

for (const locale of ['en', 'ru']) {
  const t = key => {
    expect(messages[locale][key], `${locale}: ${key}`).toBeDefined();
    return messages[locale][key];
  };

  test(`${locale}: zero, one and multiple workspaces expose roles, current marker and switching`, async ({ page }) => {
    await login(page, 'zero@example.test', locale);
    await page.goto('/workspace');
    const create = formFor(page, 'tover.workspaces.create.web/create');
    await expect(disclosureFor(create)).toHaveAttribute('open', '');
    await expect(page.getByText(t('No workspaces yet.'), { exact: true })).toBeVisible();
    await expect(page.locator('.management-table')).toHaveCount(0);
    await assertTranslated(page, locale);

    await page.goto('/account/profile');
    await formFor(page, 'tover.identity.sign-out.web/sign-out').locator('button').click();
    await login(page, 'member@example.test', locale);
    await page.goto('/workspace');
    await expect(page.locator('.management-table tbody tr')).toHaveCount(1);
    // Sign-in never selects a workspace, even the only one (07).
    await expect(page.locator('.management-current')).toHaveCount(0);
    await expect(page.locator('.management-role').last()).toHaveText(t('Member'));
    await expect(disclosureFor(create)).not.toHaveAttribute('open', '');
    await expect(page.getByRole('link', { name: t('Team'), exact: true })).toHaveCount(0);
    await open(page, 'Development workspace', t);
    await page.goto('/workspace');
    await expect(page.locator('.management-current')).toHaveText(t('Current workspace'));
    await expect(page.getByRole('link', { name: t('Team'), exact: true })).toHaveCount(0);

    await page.goto('/account/profile');
    await formFor(page, 'tover.identity.sign-out.web/sign-out').locator('button').click();
    await login(page, 'owner@example.test', locale);
    await page.goto('/workspace');
    await expect(page.locator('.management-table tbody tr')).toHaveCount(2);
    await expect(rowFor(page, 'Development workspace').locator('.management-role')).toHaveText(t('Owner'));
    await rowFor(page, 'Other workspace').getByRole('button', { name: t('Open'), exact: true }).click();
    await expect(page.locator('#stock-grid')).toBeVisible();
    await page.goto('/workspace');
    await expect(rowFor(page, 'Other workspace').locator('.management-current')).toHaveText(t('Current workspace'));
    await expect(rowFor(page, 'Development workspace').locator('.management-current')).toHaveCount(0);
    await assertTranslated(page, locale);
  });

  test(`${locale}: team tables show names, member states and pending/expired invitation actions`, async ({ page }) => {
    await login(page, 'manager@example.test', locale);
    await open(page, 'Management workspace', t);
    await page.goto('/team');
    await expect(page.locator('.management-subtitle')).toContainText('Management workspace');
    // Members are current, suspended and removed people; a legacy 'invited' membership is not a member yet.
    await expect(page.locator('.management-count')).toHaveText(['3', '2']);
    const owner = rowFor(page, 'manager@example.test');
    await expect(owner.locator('.management-name')).toHaveText('Alexandra Workspace Manager With A Long Name');
    await expect(owner.locator('td:first-child .management-secondary')).toHaveText('manager@example.test');
    await expect(rowFor(page, 'suspended-member-with-an-intentionally-long-email-address@example.test').locator('td:first-child .management-secondary')).toHaveCount(0);
    for (const [email, status] of [
      ['manager@example.test', 'Active'], ['admin@example.test', 'Active'],
      ['suspended-member-with-an-intentionally-long-email-address@example.test', 'Suspended'],
    ]) {
      await expect(rowFor(page, email).locator('.management-status')).toHaveText(t(status));
    }
    await expect(rowFor(page, 'invited@example.test')).toHaveCount(0);
    // Only a pending offer can be resent or withdrawn (05a, 05b).
    for (const [email, status, actions] of [['pending@example.test', 'Pending', 1], ['expired@example.test', 'Expired', 0]]) {
      const row = rowFor(page, email);
      await expect(row.locator('.management-status')).toHaveText(t(status));
      for (const action of ['Resend', 'Cancel']) await expect(row.getByRole('button', { name: t(action), exact: true })).toHaveCount(actions);
    }
    await assertTranslated(page, locale);

    await page.goto('/account/profile');
    await formFor(page, 'tover.identity.sign-out.web/sign-out').locator('button').click();
    await login(page, 'admin@example.test', locale);
    await open(page, 'Management workspace', t);
    await page.goto('/team');
    await expect(page.getByRole('heading', { name: t('Team'), exact: true })).toBeVisible();
    await expect(formFor(page, 'tover.invitations.issue.web/invite')).toHaveCount(1);
    await page.goto('/account/profile');
    await formFor(page, 'tover.identity.sign-out.web/sign-out').locator('button').click();
    await login(page, 'member@example.test', locale);
    await open(page, 'Development workspace', t);
    expect((await page.goto('/team')).status()).toBe(403);
    await expect(page.getByRole('alert')).toHaveText(t('Workspace administration requires an owner or admin.'));
    await page.getByRole('link', { name: t('Back to workspace choices'), exact: true }).click();
    await expect(page).toHaveURL(/\/workspace$/);
  });

  // Board 07: the other tab follows the selection, so it says which workspace its forms now belong to.
  test(`${locale}: a tab says when another tab changed the workspace`, async ({ page, context }) => {
    const changed = page.locator('#bel-navigation-notice');
    const text = name => t('The workspace was changed in another tab. “{workspace}” is open now. Unfinished input was not sent.').replace('{workspace}', name);
    await login(page, 'owner@example.test', locale);
    await open(page, 'Development workspace', t);
    await page.goto('/operations');
    await expect(changed).toHaveCount(0);
    const other = await context.newPage();
    await open(other, 'Other workspace', t);
    await expect(changed).toContainText(text('Other workspace'));
    await expect(other.locator('#bel-navigation-notice')).toHaveCount(0);
    await changed.getByRole('button', { name: t('Dismiss'), exact: true }).click();
    await expect(changed).toHaveCount(0);
    await page.reload();
    await expect(page.locator('[data-workspace-id]').first()).toHaveText('Other workspace');
    await expect(changed).toHaveCount(0);

    // An invitation typed for one workspace never reaches the other, where this person is only a member.
    await open(page, 'Development workspace', t);
    await page.goto('/team');
    const invite = formFor(page, 'tover.invitations.issue.web/invite');
    await reveal(invite);
    const email = `switched-${randomUUID()}@example.test`;
    await invite.locator('[name=email]').fill(email);
    await open(other, 'Other workspace', t);
    await expect(page.getByRole('main').getByRole('alert')).toHaveText(t('Workspace administration requires an owner or admin.'));
    await expect(changed).toContainText(text('Other workspace'));
    await open(page, 'Development workspace', t);
    await page.goto('/team');
    await expect(rowFor(page, email)).toHaveCount(0);
  });

  test(`${locale}: disclosures retain blank invalid and uncertain input, then collapse on confirmed success`, async ({ page }) => {
    await login(page, 'owner@example.test', locale);
    await page.goto('/workspace');
    const create = formFor(page, 'tover.workspaces.create.web/create');
    const createDetails = disclosureFor(create);
    await createDetails.locator('summary').focus();
    await page.keyboard.press('Enter');
    await expect(createDetails).toHaveAttribute('open', '');
    await create.evaluate(element => { element.noValidate = true; element.requestSubmit(); });
    await expect(page.getByRole('alert')).toBeVisible();
    await expect(createDetails).toHaveAttribute('open', '');
    await expect(create.locator('[name=name]')).toHaveValue('');

    await open(page, 'Development workspace', t);
    await page.goto('/team');
    const invite = formFor(page, 'tover.invitations.issue.web/invite');
    const details = await reveal(invite);
    await expect(invite.locator('[name=role]')).toHaveValue('member');
    await invite.evaluate(element => { element.noValidate = true; element.requestSubmit(); });
    await expect(page.getByRole('alert')).toBeVisible();
    await expect(details).toHaveAttribute('open', '');
    await expect(invite.locator('[name=email]')).toHaveValue('');
    await invite.locator('[name=email]').fill('owner@example.test');
    await invite.locator('[name=role]').selectOption('admin');
    await invite.locator('button').click();
    await expect(page.getByRole('alert')).toContainText(t('That person is already on the team.'));
    await expect(invite.locator('[name=role]')).toHaveValue('admin');
    await details.locator('summary').click();
    await expect(page.getByRole('alert')).toBeVisible();
    await reveal(invite);

    let attempts = 0;
    await page.route('**/action/tover.invitations.issue.web/invite', route => { attempts += 1; return route.abort('failed'); });
    const email = `management-${randomUUID()}@example.test`;
    await invite.locator('[name=email]').fill(email);
    await invite.locator('button').click();
    await expect(page.locator('#bel-navigation-notice')).toContainText(t('The request could not be confirmed. Your input has been kept; check the result before trying again.'));
    await expect(details).toHaveAttribute('open', '');
    await expect(invite.locator('[name=email]')).toHaveValue(email);
    await expect(invite.locator('[name=role]')).toHaveValue('admin');
    await page.waitForTimeout(1200);
    expect(attempts).toBe(1);
    await page.unroute('**/action/tover.invitations.issue.web/invite');
    await invite.locator('button').click();
    await expect(rowFor(page, email)).toBeVisible();
    await expect(details).not.toHaveAttribute('open', '');
    await reveal(invite);
    await expect(invite.locator('[name=email]')).toHaveValue('');
    await expect(invite.locator('[name=role]')).toHaveValue('member');
    await rowFor(page, email).getByRole('button', { name: t('Cancel'), exact: true }).click();
    // A withdrawn offer stays listed as cancelled, without actions (05b).
    await expect(rowFor(page, email).locator('.management-status')).toHaveText(t('Cancelled'));
    await expect(rowFor(page, email).getByRole('button', { name: t('Cancel'), exact: true })).toHaveCount(0);
  });

  test(`${locale}: narrow management pages preserve actions and wrap content in both themes`, async ({ page }) => {
    await login(page, 'manager@example.test', locale);
    for (const theme of ['light', 'dark']) {
      await page.evaluate(value => localStorage.setItem('tover-v2-theme', value), theme);
      for (const path of ['/team', '/workspace']) {
        await page.setViewportSize({ width: 390, height: 844 });
        await page.goto(path);
        await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
        expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
        await expect(page.locator('.management-mobile-meta').first()).toBeVisible();
        await expect(page.locator('.management-table .management-role').first()).not.toBeVisible();
        for (const button of await page.locator('.management-actions button:visible').all()) {
          const bounds = await button.boundingBox();
          expect(bounds.height).toBeGreaterThanOrEqual(44);
          expect(bounds.width).toBeGreaterThanOrEqual(44);
        }
        await assertTranslated(page, locale);
      }
    }
  });

  test(`${locale}: managers change roles, suspend, reinstate, remove and hand over ownership; the old Owner leaves`, async ({ page, browser, baseURL }) => {
    const person = name => `actions-${name}-${locale}@example.test`;
    const workspace = `Actions ${locale}`;
    const member = (action, email) => rowFor(page, email).locator(`form[action="/action/tover.memberships.web/${action}"]`);
    const outcome = page.locator('p.management-status[role=status]');
    const role = email => rowFor(page, email).locator('td.management-role');
    const status = email => rowFor(page, email).locator('td.management-status');
    async function confirm(action, email, reason) {
      const form = member(action, email);
      await reveal(form);
      if (reason) await form.locator('[name=reason]').fill(reason);
      await form.locator('button').click();
    }

    // An Admin sees no actions on an Owner's row and manages Members.
    await login(page, person('admin'), locale);
    await open(page, workspace, t);
    await page.goto('/team');
    await expect(rowFor(page, person('owner')).locator('form')).toHaveCount(0);
    await expect(member('suspend', person('member'))).toHaveCount(1);
    await expect(member('grant-ownership', person('member'))).toHaveCount(0);
    await page.goto('/account/profile');
    await formFor(page, 'tover.identity.sign-out.web/sign-out').locator('button').click();

    await login(page, person('owner'), locale);
    await open(page, workspace, t);
    await page.goto('/team');
    // Nobody suspends or removes their own row.
    await expect(member('suspend', person('owner'))).toHaveCount(0);
    await expect(member('remove-member', person('owner'))).toHaveCount(0);

    // The warning shows only while the manager's own role would become Member.
    const own = member('change-role', person('owner'));
    const warning = own.getByText(t('Changing your own role to Member removes your access to this page.'));
    await expect(warning).not.toBeVisible();
    await own.locator('[name=role]').selectOption('member');
    await expect(warning).toBeVisible();
    await own.locator('[name=role]').selectOption('admin');
    await expect(warning).not.toBeVisible();

    const change = member('change-role', person('member'));
    // A reason over 500 characters is refused whole; the role and the reason stay entered.
    await change.locator('[name=role]').selectOption('admin');
    await change.locator('[name=reason]').fill('x'.repeat(501));
    await change.locator('button').click();
    await expect(page.getByRole('alert')).toContainText(t('The reason can be at most 500 characters.'));
    await expect(change.locator('[name=role]')).toHaveValue('admin');
    await expect(change.locator('[name=reason]')).toHaveValue('x'.repeat(501));
    await expect(role(person('member'))).toHaveText(t('Member'));
    await change.locator('[name=reason]').fill('');
    await change.locator('[name=role]').selectOption('admin');
    await change.locator('button').click();
    await expect(outcome).toHaveText(t('Role changed.'));
    await expect(role(person('member'))).toHaveText(t('Admin'));

    // A form reviewed before another change is refused and changes nothing.
    const stale = member('suspend', person('member'));
    await reveal(stale);
    await stale.locator('[name=expected-revision]').evaluate(input => { input.value = '1'; });
    await stale.locator('button').click();
    await expect(page.getByRole('alert')).toContainText(t('This member was changed. Check their row and try again.'));
    await page.goto('/team');
    await expect(status(person('member'))).toHaveText(t('Active'));

    // The suspended member's open page leaves the workspace by itself, without any action there.
    const memberContext = await browser.newContext({ baseURL });
    const memberPage = await memberContext.newPage();
    await login(memberPage, person('member'), locale);
    await open(memberPage, workspace, t);
    await expect(memberPage.locator('#stock-grid')).toBeVisible();
    await confirm('suspend', person('member'), 'Holiday cover ended');
    await memberPage.waitForURL(url => url.pathname === '/workspace', { timeout: 10_000 });
    await expect(rowFor(memberPage, workspace)).toHaveCount(0);
    await memberContext.close();
    await expect(outcome).toHaveText(t('Access suspended.'));
    await expect(status(person('member'))).toContainText(t('Suspended'));
    await expect(status(person('member'))).toContainText('Holiday cover ended');
    await expect(role(person('member'))).toHaveText(t('Admin'));
    await confirm('reinstate', person('member'));
    await expect(outcome).toHaveText(t('Access reinstated.'));
    await expect(status(person('member'))).toHaveText(t('Active'));

    await confirm('remove-member', person('admin'));
    await expect(outcome).toHaveText(t('Removed from the workspace.'));
    await expect(status(person('admin'))).toHaveText(t('Removed'));
    await expect(rowFor(page, person('admin')).locator('summary', { hasText: t('Invite again') })).toHaveCount(1);
    await rowFor(page, person('admin')).locator('summary', { hasText: t('Invite again') }).click();
    await rowFor(page, person('admin')).getByRole('button', { name: t('Send invitation'), exact: true }).click();
    await expect(page.locator('tr[data-invitation-id]').filter({ hasText: person('admin') }).locator('.management-status')).toHaveText(t('Pending'));

    await confirm('grant-ownership', person('heir'));
    await expect(outcome).toHaveText(t('Ownership granted.'));
    await expect(role(person('heir'))).toHaveText(t('Owner'));

    await confirm('transfer-ownership', person('member'));
    await expect(outcome).toHaveText(t('Ownership transferred. You are now an Admin.'));
    await expect(role(person('member'))).toHaveText(t('Owner'));
    await expect(role(person('owner'))).toHaveText(t('Admin'));
    await assertTranslated(page, locale);

    // The former Owner, now Admin, leaves from workspace settings and lands on the chooser without it.
    await page.goto('/settings');
    const leave = formFor(page, 'tover.memberships.departure.web/leave');
    await reveal(leave);
    await Promise.all([page.waitForURL(url => url.pathname === '/workspace'), leave.locator('button').click()]);
    await expect(page.locator('p.management-status[role=status]')).toHaveText(t('You left {workspace}.').replace('{workspace}', workspace));
    await expect(rowFor(page, workspace)).toHaveCount(0);
  });

  test(`${locale}: native POST fallback creates, opens and invites without JavaScript`, async ({ browser, baseURL }) => {
    const context = await browser.newContext({ baseURL, javaScriptEnabled: false, locale: locale === 'ru' ? 'ru-RU' : 'en-US' });
    const page = await context.newPage();
    try {
      await login(page, `native-${locale}@example.test`, locale);
      const create = formFor(page, 'tover.workspaces.create.web/create');
      const workspace = `Native ${locale} ${randomUUID()}`;
      await expect(disclosureFor(create)).toHaveAttribute('open', '');
      await create.locator('[name=name]').fill(workspace);
      await Promise.all([page.waitForNavigation(), create.locator('button').click()]);
      await page.goto('/workspace');
      await expect(disclosureFor(create)).not.toHaveAttribute('open', '');
      await Promise.all([page.waitForNavigation(), rowFor(page, workspace).getByRole('button', { name: t('Open'), exact: true }).click()]);
      await page.goto('/team');
      const invite = formFor(page, 'tover.invitations.issue.web/invite');
      await disclosureFor(invite).locator('summary').click();
      const email = `native-invite-${randomUUID()}@example.test`;
      await invite.locator('[name=email]').fill(email);
      await Promise.all([page.waitForNavigation(), invite.locator('button').click()]);
      await expect(rowFor(page, email)).toBeVisible();
      await expect(disclosureFor(invite)).not.toHaveAttribute('open', '');
      await expect(page.getByRole('alert')).toHaveCount(0);
    } finally { await context.close(); }
  });
}
