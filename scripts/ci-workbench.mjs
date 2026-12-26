import assert from 'node:assert/strict';

async function checkJobsTable(page, draft, mobile) {
  const table = page.locator('.jobs-table-scroll[aria-busy="false"] .el-table');
  await table.locator('.job-object a', { hasText: draft.name }).first().waitFor();
  const scrollbar = table.locator('.el-table__body-wrapper > .el-scrollbar');
  const body = scrollbar.locator(':scope > .el-scrollbar__wrap');
  if (mobile) {
    await scrollbar.locator('.el-scrollbar__bar.is-horizontal .el-scrollbar__thumb').waitFor();
    assert.equal(await body.getAttribute('role'), 'region');
    assert.equal(await body.getAttribute('aria-label'), await page.locator('#jobs-title').innerText());
  }
  assert.equal(await body.evaluate(el => el.scrollWidth > el.clientWidth + 1), mobile);
  assert.equal(await body.getAttribute('tabindex'), mobile ? '0' : null);
  await table.locator('thead input[type="checkbox"]').focus();
  await page.keyboard.press('Tab');
  if (mobile) {
    assert.ok(await body.evaluate(el => el.matches(':focus-visible') && getComputedStyle(el).outlineStyle !== 'none'));
    await page.keyboard.press('ArrowRight');
    await page.waitForFunction(el => el.scrollLeft > 0, await body.elementHandle());
    await page.keyboard.press('Tab');
  }
  assert.ok(await table.locator('tbody input[type="checkbox"]').first().evaluate(el => el === document.activeElement));
}

// Run on the authenticated jobs page. Use the installed Element Plus DOM and keyboard behavior.
export async function checkWorkbench(page, viewport, { act, api, draft }) {
  const mobile = viewport.width < 768;
  await page.setViewportSize(viewport);
  const trigger = page.getByTestId('command-palette-trigger');
  const palette = page.getByTestId('command-palette-dialog');
  const input = page.getByTestId('command-palette-input');
  const close = palette.getByRole('button');
  await trigger.click();
  await palette.waitFor();
  const focused = element => element === document.activeElement;
  assert.ok(await input.evaluate(focused));
  for (const [key, target] of [['Shift+Tab', close], ['Tab', input], ['Tab', close]]) {
    await page.keyboard.press(key);
    assert.ok(await target.evaluate(focused));
  }
  await page.keyboard.press('Escape');
  await palette.waitFor({ state: 'hidden' });
  assert.ok(await trigger.evaluate(focused));

  await checkJobsTable(page, draft, mobile);
  const toggle = page.locator('.collapse-btn');
  if (mobile) {
    await toggle.click();
    await page.locator('.mobile-nav-drawer .el-drawer__close-btn').focus();
    await page.keyboard.press('Tab');
  } else {
    await toggle.focus();
    await page.keyboard.press('Shift+Tab');
  }
  const menu = page.getByRole('menuitem');
  assert.ok(await page.locator('[role="menuitem"][tabindex="0"]').evaluate(focused));
  await page.keyboard.press('End');
  assert.ok(await menu.last().evaluate(focused));
  await page.keyboard.press('ArrowDown');
  assert.ok(await menu.first().evaluate(focused));
  const schedules = page.locator('[data-menu-path="/operations/schedules"]');
  for (let i = 0, count = await menu.count(); i < count && !await schedules.evaluate(focused); i++) {
    await page.keyboard.press('ArrowDown');
  }
  assert.ok(await schedules.evaluate(focused));
  const list = await act('GET', `${api}/etl/schedules`, 200, () => page.keyboard.press('Enter'), { page: 1, pageSize: 20 });
  // The disposable CI database has a draft and no schedules yet.
  assert.equal(list.page, 1);
  assert.equal(list.pageSize, 20);
  assert.equal(list.total, 0);
  assert.deepEqual(list.records, []);
  await page.getByRole('heading', { level: 1, name: /^(调度管理|Schedules)$/ }).waitFor();
  await page.locator('.mobile-nav-drawer').waitFor({ state: 'hidden' });
  for (const selector of ['body', '.app-header', '.app-main', '.schedule-list']) {
    assert.ok(await page.locator(selector).evaluate(item => item.scrollWidth <= item.clientWidth + 1), selector);
  }

  assert.equal(await page.locator('.schedule-list .el-alert--error').count(), 0);
  const flows = await act('GET', `${api}/etl/flows`, 200,
    () => page.locator('.schedule-actions .el-button--primary').click(), { page: 1, pageSize: 100 });
  assert.ok(flows.records.some(flow => flow.id === draft.id && flow.name === draft.name));
  const form = page.getByRole('dialog', { name: /^(新建调度|Create schedule)$/ });
  const option = form.locator(`#schedule-flow-options option[value="${draft.id}"]`);
  await option.waitFor({ state: 'attached' });
  assert.ok((await option.textContent()).includes(draft.name));
  const confirm = form.locator('.el-dialog__footer .el-button--primary');
  const reachable = button => {
    const box = button.getBoundingClientRect();
    return box.left >= 0 && box.top >= 0 && box.right <= innerWidth && box.bottom <= innerHeight &&
      button.contains(document.elementFromPoint(box.x + box.width / 2, box.y + box.height / 2));
  };
  // Wait for the opening animation without scrolling the footer into view.
  await form.locator('.el-dialog__headerbtn').click({ trial: true });
  assert.ok(await confirm.evaluate(reachable));
  await form.locator('.retry-field .el-input-number__increase').click();
  assert.equal(await form.locator('.retry-field input').inputValue(), '1');
  await form.getByTestId('retry-max-delay').waitFor();
  await form.locator('textarea').scrollIntoViewIfNeeded();
  assert.ok(await form.locator('.el-dialog__body').evaluate(body => body.scrollTop > 0 && body.scrollWidth <= body.clientWidth + 1));
  assert.ok(await confirm.evaluate(reachable));
  await form.locator('.el-dialog__headerbtn').click();
  await form.waitFor({ state: 'hidden' });
  return viewport;
}
