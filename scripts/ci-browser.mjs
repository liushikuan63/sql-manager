#!/usr/bin/env node
// CI only: test the distributed build and its real backend in a fresh browser profile.
import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { mkdir, writeFile } from 'node:fs/promises';
import { pathToFileURL } from 'node:url';
import { checkWorkbench } from './ci-workbench.mjs';

const base = 'http://127.0.0.1:14173/sql-manager';
const jobs = `${base}/jobs`;
const api = '/sql-manager/api';
const flows = `${api}/etl/flows`;
const name = `CI-${randomUUID()}`;
const { CI_PLAYWRIGHT, GITHUB_ACTIONS, GITHUB_SHA, INITIAL_ADMIN_USERNAME, INITIAL_ADMIN_PASSWORD } = process.env;
assert.ok(GITHUB_ACTIONS === 'true' && GITHUB_SHA && INITIAL_ADMIN_USERNAME && INITIAL_ADMIN_PASSWORD && CI_PLAYWRIGHT);
const { chromium } = await import(pathToFileURL(CI_PLAYWRIGHT));
const browser = await chromium.launch({ channel: 'chrome', headless: true, chromiumSandbox: true });
let phase = '打开受保护路由';
try {
  const page = await browser.newPage({ viewport: { width: 1440, height: 960 }, locale: 'zh-CN' });
  let errors = 0;
  page.on('pageerror', () => { errors++; });
  page.on('console', message => {
    if (message.type() === 'error') errors++;
  });
  page.setDefaultTimeout(20000);

  // Couple each UI action to the exact API reply; a 200 SPA fallback is not evidence.
  async function act(method, path, status, action, query = {}) {
    const [response] = await Promise.all([
      page.waitForResponse(r => {
        const url = new URL(r.url());
        return url.origin === new URL(base).origin && url.pathname === path && r.request().method() === method
          && Object.entries(query).every(([key, value]) => url.searchParams.get(key) === String(value));
      }),
      action()
    ]);
    assert.equal(response.status(), status);
    assert.match(response.headers()['content-type'], /^application\/json\b/i);
    const result = await response.json();
    assert.equal(result.code, 0);
    return result.data;
  }

  await page.goto(jobs);
  await page.waitForURL(url => url.pathname === '/sql-manager/login' && url.searchParams.get('redirect') === '/jobs');
  phase = '表单登录与加载列表';
  await page.locator('.login-form input[autocomplete="username"]').fill(INITIAL_ADMIN_USERNAME);
  await page.locator('.login-form input[type="password"]').fill(INITIAL_ADMIN_PASSWORD);
  const list = await act('GET', flows, 200, async () => {
    const user = await act('POST', `${api}/auth/login`, 200, () => page.locator('.login-submit').click());
    assert.ok(user?.token && user.username === INITIAL_ADMIN_USERNAME);
  });
  assert.ok(Array.isArray(list.records));
  await page.waitForURL(jobs);
  await page.locator('#jobs-title').waitFor();

  phase = '创建草稿';
  await page.locator('.jobs-actions button.el-button--primary').click();
  await page.waitForURL(url => url.pathname === '/sql-manager/jobs/new');
  await page.getByTestId('job-tab-settings').click();
  await page.locator('#flow-name').fill(name);
  const draft = await act('POST', flows, 201, () => page.getByTestId('save-flow').click());
  assert.equal(draft.name, name);
  assert.match(draft.id, /^[\da-f-]{36}$/i);
  await page.waitForURL(url => url.pathname === `/sql-manager/jobs/${draft.id}`);

  // Wait for the route's initial GET to finish before matching the reload GET.
  await page.locator('.flow-designer[aria-busy="false"] #designer-title', { hasText: name }).waitFor();
  phase = '刷新后从管理库复读';
  const saved = await act('GET', `${flows}/${draft.id}`, 200, () => page.reload());
  assert.equal(saved.name, name);
  assert.equal(saved.id, draft.id);
  assert.equal(saved.revision, draft.revision);
  await page.locator('#designer-title', { hasText: name }).waitFor();
  await page.getByTestId('job-tab-settings').click();
  assert.equal(await page.locator('#flow-name').inputValue(), name);
  assert.equal(errors, 0);
  await mkdir('evidence');
  await page.screenshot({ path: 'evidence/draft.png', animations: 'disabled' });

  const uiChecks = [];
  for (const viewport of [{ width: 1280, height: 600 }, { width: 390, height: 640 }, { width: 320, height: 480 }]) {
    phase = `${viewport.width}px 作业表格、导航、快捷跳转与调度弹窗`;
    await page.goto(jobs);
    await page.locator('#jobs-title').waitFor();
    uiChecks.push(await checkWorkbench(page, viewport, { act, api, draft }));
  }
  assert.equal(errors, 0);
  const report = {
    gitSha: GITHUB_SHA, browser: browser.version(), scenario: 'login-create-reload',
    passed: 1, failed: 0, skipped: 0, revision: saved.revision, uiChecks
  };
  await writeFile('evidence/browser.json', `${JSON.stringify(report)}\n`, { flag: 'wx' });
} catch {
  // Do not log the Playwright call trace, form input, token, response bodies or page source.
  throw new Error(`浏览器关键路径失败：${phase}`);
} finally {
  await browser.close();
}
