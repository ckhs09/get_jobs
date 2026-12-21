import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import fs from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', 'out');
const modulePath = process.env.PLAYWRIGHT_MODULE;
const { chromium } = modulePath ? await import(pathToFileURL(modulePath).href) : await import('playwright');
const results = [];
const requests = [];
let mode = 'models', delay = 0, emptyConfig = false;
const server = http.createServer(async (req, res) => {
  try {
    const pathname = decodeURIComponent(new URL(req.url, 'http://localhost').pathname);
    const clean = pathname === '/' ? '/index.html' : path.extname(pathname) ? pathname : pathname + '.html';
    const target = path.resolve(root, '.' + clean);
    if (!target.startsWith(root + path.sep)) { res.writeHead(403); res.end(); return; }
    const data = await fs.readFile(target);
    const type = { '.html': 'text/html', '.js': 'application/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.txt': 'text/plain' }[path.extname(target)] || 'application/octet-stream';
    res.writeHead(200, { 'Content-Type': type }); res.end(data);
  } catch { res.writeHead(404); res.end(); }
});
await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
const origin = `http://127.0.0.1:${server.address().port}`;
const browser = await chromium.launch({ executablePath: process.env.CHROME_PATH, headless: true });
try {
 const context = await browser.newContext();
 await context.route('**/*', async route => {
   const url = new URL(route.request().url());
   if (url.pathname.startsWith('/api/')) {
     const cors = { 'Access-Control-Allow-Origin': '*', 'Access-Control-Allow-Headers': 'content-type', 'Access-Control-Allow-Methods': 'GET, POST, OPTIONS', 'Content-Type': 'application/json' };
     if (route.request().method() === 'OPTIONS') { await route.fulfill({ status: 204, headers: cors }); return; }
     const body = route.request().postDataJSON(); requests.push({ path: url.pathname, body });
     let data;
     if (url.pathname === '/api/health') data = { status: 'UP', success: true };
     else if (url.pathname === '/api/config') data = { success: true, data: emptyConfig ? {} : { BASE_URL: 'https://primary.example.invalid/v1', API_KEY: 'mock-primary', MODEL: 'manual-old-model', FALLBACK_BASE_URL: 'https://fallback.example.invalid', FALLBACK_API_KEY: 'mock-fallback', FALLBACK_MODEL: 'fallback-old-model' } };
     else if (url.pathname === '/api/ai/config') data = { success: true, data: { introduce: '虚构简历：演示项目', prompt: '' } };
     else if (url.pathname.startsWith('/api/ai/workbench/')) {
       const op = url.pathname.split('/').pop();
       const localMode = mode;
       if (delay) await new Promise(resolve => setTimeout(resolve, delay));
       data = { channel: body.channel === 'fallback' ? '备用' : '主', model: body.model, elapsedMs: 12, requestOk: true, category: 'OK' };
       if (op === 'models') data.models = ['model-alpha', 'model-beta'];
       if (localMode === 'failure') data = { ...data, requestOk: false, category: 'AUTH', detail: '鉴权失败' };
       if (op === 'test') data.reply = 'OK';
       if (op === 'preview') data = { ...data, qualityOk: false, validation: '岗位不匹配', diagnostic: '虚构诊断：仅本地样本' };
     } else { throw new Error('Unexpected API request: ' + url.pathname); }
     try { await route.fulfill({ status: 200, headers: cors, body: JSON.stringify(data) }); } catch {}
     return;
   }
   if (url.origin === origin) { await route.continue(); return; }
   await route.abort(); // No non-local request is permitted, including the author service.
 });
 const page = await context.newPage();
 const errors = []; page.on('pageerror', e => errors.push(e.message));
 await page.goto(origin + '/ai-workbench');
 await page.getByText('已读取本地配置。', { exact: false }).waitFor();
 const main = page.locator('div').filter({ has: page.getByRole('heading', { name: '主通道', exact: true }) }).filter({ has: page.getByRole('button', { name: '获取模型', exact: true }) });
 // The smallest card matching heading and button, independent of outer page wrappers.
 const cards = page.locator('[data-slot="card"]');
 const primary = (await cards.count()) ? cards.filter({ has: page.getByRole('heading', { name: '主通道', exact: true }) }) : page.getByText('主通道', { exact: true }).locator('..').locator('..');
 const fallback = (await cards.count()) ? cards.filter({ has: page.getByRole('heading', { name: '备用通道', exact: true }) }) : page.getByText('备用通道', { exact: true }).locator('..').locator('..');
 const pInputs = primary.locator('input');
 const bInputs = fallback.locator('input');
 await primary.getByRole('checkbox').check();
 mode = 'failure'; await primary.getByRole('button', { name: '获取模型', exact: true }).click();
 await primary.getByText('鉴权失败', { exact: true }).waitFor();
 assert.equal(await pInputs.nth(3).inputValue(), 'manual-old-model'); results.push('failed-list-preserves-manual-model');
 mode = 'models'; await primary.getByRole('button', { name: '获取模型', exact: true }).click();
 await primary.locator('select option[value="model-alpha"]').waitFor({ state: 'attached' });
 await primary.getByPlaceholder('搜索已获取的模型').fill('beta');
 assert.equal(await primary.locator('select option[value="model-alpha"]').count(), 0);
 await primary.locator('select').selectOption('model-beta');
 assert.equal(await pInputs.nth(3).inputValue(), 'model-beta'); results.push('model-search-selection-and-manual-input');
 await pInputs.nth(0).fill('https://new-provider.example.invalid/v1');
 assert.equal(await primary.getByRole('checkbox').isChecked(), false);
 assert.equal(await primary.getByRole('button', { name: '获取模型', exact: true }).isDisabled(), true); results.push('service-change-requires-key-confirmation');
 await primary.getByRole('checkbox').check();
 delay = 400; const oldCalls = requests.length;
 await primary.getByRole('button', { name: '获取模型', exact: true }).click();
 assert.equal(await primary.getByRole('button', { name: '获取模型', exact: true }).isDisabled(), true); results.push('duplicate-click-disabled-while-pending');
 await page.waitForFunction(() => true); await page.waitForTimeout(80);
 await pInputs.nth(1).fill('mock-new-key'); await page.waitForTimeout(500);
 assert.equal(await primary.locator('select option[value="model-alpha"]').count(), 0);
 assert.equal(await primary.getByRole('checkbox').isChecked(), false); results.push('late-response-ignored-after-key-edit');
 delay = 0;
 await fallback.getByRole('checkbox').check();
 page.once('dialog', async dialog => { assert.match(dialog.message(), /不含简历/); await dialog.accept(); });
 await fallback.getByRole('button', { name: '测试所选模型（可能收费）', exact: true }).click();
 await fallback.getByText('OK', { exact: true }).waitFor();
 const testRequest = requests.filter(r => r.path.endsWith('/test')).at(-1);
 assert.equal(testRequest.body.channel, 'fallback'); assert.equal(testRequest.body.apiKey, 'mock-fallback'); assert.equal(testRequest.body.resume, undefined); results.push('single-selected-channel-test-no-resume');
 await page.locator('textarea').last().fill('虚构岗位描述样本');
 page.once('dialog', async dialog => { assert.match(dialog.message(), /简历/); await dialog.accept(); });
 await fallback.getByRole('button', { name: '预览打招呼效果（含简历）', exact: true }).click();
 await fallback.getByText('招呼校验：未通过（不是连接失败）', { exact: true }).waitFor();
 assert.equal(requests.filter(r => r.path.includes('/boss') || r.path.includes('/start')).length, 0);
 assert.equal(requests.filter(r => r.path === '/api/config' && r.body).length, 0); results.push('preview-separates-request-and-quality-no-save-or-boss');
 assert.deepEqual(errors, []);
 if (process.env.UI_SCREENSHOT) await page.screenshot({ path: process.env.UI_SCREENSHOT, fullPage: true });
 emptyConfig = true; await page.reload(); await page.getByText('已读取本地配置。', { exact: false }).waitFor();
 const fresh = page.getByText('主通道', { exact: true }).locator('..').locator('..').locator('input');
 assert.equal(await fresh.nth(0).inputValue(), 'https://api.chatnest.top/v1');
 assert.equal(await fresh.nth(1).inputValue(), ''); assert.equal(await fresh.nth(3).inputValue(), '');
 results.push('fresh-config-default-base-with-empty-key-and-model');

 console.log(JSON.stringify({ pass: true, results, requests: requests.length, pageErrors: errors.length }, null, 2));
 await context.close();
} finally { await browser.close(); await new Promise(resolve => server.close(resolve)); }