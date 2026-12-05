const { test, expect } = require('@playwright/test');
const fs = require('node:fs/promises');
const os = require('node:os');
const path = require('node:path');
const API = '/api/knowledge-base';
const CIPHER = 'GLADOS-SHARE\nformat: 1\npayload: encrypted-fixture\n';
const PASSWORD = 'ONCE-ONLY-PASSWORD';
const storeTypes = [
    { type: 'qdrant', displayName: 'Qdrant', fields: [{ key: 'url', label: '向量库 URL', kind: 'URL', required: true }, { key: 'apiKey', label: '向量库 API Key', kind: 'SECRET' }, { key: 'collectionPrefix', label: '集合前缀', kind: 'TEXT', defaultValue: 'glados_' }], capabilities: { discover: true, readAfterWrite: true, maxTopK: 100 } },
    { type: 'cloud', displayName: '测试向量云', fields: [{ key: 'url', label: 'Endpoint', kind: 'URL', required: true }, { key: 'options.database', label: '数据库令牌', kind: 'SECRET', required: true }, { key: 'options.region', label: '区域', kind: 'SELECT', choices: ['cn', 'us'], defaultValue: 'cn', required: true }], capabilities: { discover: false, readAfterWrite: false, maxTopK: 20 } },
];
function preview(overrides = {}) {
    return { configRevision: 7, label: '测试配置', providers: [{ name: 'demo', status: 'conflict' }], models: [{ id: 'demo-model', status: 'new' }], knowledgeBase: { store: { status: 'conflict' } }, warnings: [], ...overrides };
}
async function boot(page, route = '/#knowledge', custom = {}) {
    const calls = [];
    page.desktopErrors = [];
    page.on('pageerror', (error) => page.desktopErrors.push(error.message));
    let prefs = { theme: 'dark', closeToTray: true, autoLaunch: false, onboardingDone: true, notifications: { approval: true, taskDone: true, busyIdle: false } };
    await page.addInitScript((initial) => {
        localStorage.setItem('deskApiBase', location.origin);
        let prefs = initial, onPrefs = () => {};
        window.glaDOS = {
            platform: 'darwin', getPrefs: async () => ({ prefs }),
            setPrefs: async (patch) => { prefs = { ...prefs, ...patch }; onPrefs(prefs); return { ok: true, prefs }; },
            getAuthStatus: async () => ({ authEnabled: false, authenticated: true, username: 'test' }),
            getBackendStatus: async () => ({ state: 'running' }),
            onPrefsChanged: (fn) => { onPrefs = fn; }, onBackendStateChange() {}, onWindowFocus() {}, onDeepLink() {}, rendererReady: async () => {},
        };
    }, prefs);
    const defaults = {
        [API + '/status']: { storeConfigured: true, embeddingConfigured: true, usable: true, vectorReady: true, agentToolRegistered: true },
        [API + '/store/types']: storeTypes,
        [API + '/store']: { type: 'qdrant', url: 'http://localhost:6333', apiKey: '****', collectionPrefix: 'glados_', configured: true, options: {} },
        [API + '/embedding']: { protocol: 'openai-compatible', baseUrl: 'http://localhost:11434/v1', apiKey: '****', model: 'bge-m3', dimension: 1024, configured: true },
        [API + '/sync-check']: { enabled: false, intervalValue: 1, intervalUnit: 'HOURS', alertOnMismatch: true, autoFix: false },
        // 默认落在本地轨（页面的默认 Tab），backend 字段由服务端给出，前端不靠"有没有配置"猜。
        [API + '/bases']: [{ kbId: '项目资料', backend: 'local', documentCount: 1, chunkCount: 2, physicalName: 'glados_project' }],
        [API + '/bases/项目资料/scopes']: { scopes: [{ scopeId: 'scope-1', name: '项目文档' }] },
        [API + '/bases/项目资料/documents']: { total: 1, documents: [{ documentId: 'doc-1', title: '使用手册', relativePath: 'docs/guide.md', chunks: 2, ingestedAt: Date.now() }] },
        '/api/providers': [{ name: 'demo', displayName: '测试提供商', apiKey: 'sk-****demo' }],
        '/api/models': [{ name: 'demo-model', provider: 'demo', model: 'demo-id' }],
        '/api/config/model': { model: 'demo-model' }, '/api/config/agent': {},
        '/api/sessions': [{ key: 'web:a', title: '项目分析', updatedAt: Date.now() }, { key: 'web:b', title: '日常对话', updatedAt: Date.now() - 86400000 }],
        '/api/sessions/web:a': [], '/api/sessions/web:b': [], '/api/subagents': [], '/api/security/approvals': [],
    };
    await page.route('**/api/**', async (route) => {
        const request = route.request(); const url = new URL(request.url());
        const path = decodeURIComponent(url.pathname);
        const call = { path, method: request.method(), query: Object.fromEntries(url.searchParams), body: request.postData() ? request.postDataJSON() : null };
        calls.push(call);
        const handler = custom[call.method + ' ' + path] ?? custom[path];
        if (typeof handler === 'function') return handler(route, call);
        const value = handler ?? defaults[path] ?? (call.method === 'GET' ? {} : { success: true });
        await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(value) });
    });
    await page.goto(route);
    const navItems = page.locator('#nav .nav-item');
    await expect(navItems).toHaveCount(7);
    expect(await navItems.evaluateAll((items) => items.map((item) => item.dataset.page)))
        .toEqual(['chat', 'cron', 'workspace', 'capabilities', 'experts', 'knowledge', 'settings']);
    return calls;
}

test.afterEach(async ({ page }) => { expect(page.desktopErrors || []).toEqual([]); });

test('对话压缩强度选择器与其他控件右对齐并适应窄窗口', async ({ page }) => {
    const calls = await boot(page, '/#settings?tab=compression');
    const intensity = page.getByLabel('对话压缩强度', { exact: true });
    const retain = page.getByLabel('压缩后保留消息数', { exact: true });
    await expect(intensity).toHaveValue('BALANCED');
    for (const width of [1280, 1600, 900]) {
        await page.setViewportSize({ width, height: 900 });
        const selectBox = await intensity.boundingBox();
        const inputBox = await retain.boundingBox();
        expect(Math.abs((selectBox.x + selectBox.width) - (inputBox.x + inputBox.width))).toBeLessThan(1);
    }
    await intensity.selectOption('DETAILED');
    await expect.poll(() => calls.some((call) => call.path === '/api/config/agent' && call.method === 'PUT' && call.body.compressIntensity === 'DETAILED')).toBe(true);
    await page.setViewportSize({ width: 600, height: 900 });
    const bounds = await intensity.evaluate((element) => {
        const select = element.getBoundingClientRect();
        const row = element.closest('.set-row').getBoundingClientRect();
        return { left: select.left - row.left, right: row.right - select.right };
    });
    expect(bounds.left).toBeGreaterThanOrEqual(0);
    expect(bounds.right).toBeGreaterThanOrEqual(0);
});

test('暗色开关、分段按钮与普通按钮可区分；会话间距与标题字重明确', async ({ page }) => {
    await boot(page, '/#settings?tab=appearance');
    const on = page.getByRole('checkbox', { name: '关闭窗口时最小化到托盘', exact: true });
    const off = page.getByRole('checkbox', { name: '开机自启', exact: true });
    await expect(on).toBeChecked(); await expect(off).not.toBeChecked();
    const track = (locator) => locator.evaluate((el) => getComputedStyle(el.nextElementSibling).backgroundColor);
    const onStyle = await track(on), offStyle = await track(off);
    expect(onStyle).not.toBe(offStyle);
    await expect(page.getByRole('tab', { name: '暗色', exact: true })).toHaveAttribute('aria-selected', 'true');
    expect(await page.getByRole('tab', { name: '暗色', exact: true }).evaluate((el) => getComputedStyle(el).backgroundColor)).not.toBe(await page.getByRole('tab', { name: '亮色', exact: true }).evaluate((el) => getComputedStyle(el).backgroundColor));
    await page.screenshot({ path: 'test-results/desktop-appearance-dark.png' });
    await page.evaluate(() => { location.hash = '#/chat?session=web:a'; });
    await expect(page.locator('.chat-sess')).toHaveCount(2);
    expect(await page.locator('.chat-list').evaluate((el) => parseFloat(getComputedStyle(el).gap))).toBeGreaterThanOrEqual(8);
    expect(await page.locator('.chat-head-title').evaluate((el) => Number(getComputedStyle(el).fontWeight))).toBeGreaterThanOrEqual(700);
    await page.screenshot({ path: 'test-results/desktop-chat-dark.png' });
});

test('知识库加载文档、按文档检索并精确删除', async ({ page }) => {
    const calls = await boot(page, '/#knowledge', { ['POST ' + API + '/bases/项目资料/search']: [{ docId: 'chunk-1', text: '手册中的配置说明', score: 0.93, metadata: { title: '使用手册', chunkIndex: 0 } }] });
    await expect(page.getByRole('tab', { name: /本地知识库/ })).toHaveAttribute('aria-selected', 'true');
    await expect(page.locator('.kb-bases')).toContainText('项目资料');
    await expect(page.locator('.kb-document')).toContainText('使用手册');
    expect(await page.locator('.kb-page').textContent()).not.toMatch(/null|\[object HTML/);
    await page.screenshot({ path: 'test-results/desktop-knowledge-main-dark.png' });
    await page.getByRole('button', { name: '检索此文档', exact: true }).click();
    await page.getByRole('textbox', { name: '检索问题', exact: true }).fill('如何配置？');
    await page.getByRole('button', { name: '开始检索', exact: true }).click();
    await expect(page.locator('.kb-search-hit')).toContainText('相关度 93%');
    expect(calls.find((call) => call.path.endsWith('/search')).body).toEqual({ query: '如何配置？', topK: 5, documentId: 'doc-1' });
    await page.getByRole('button', { name: '关闭', exact: true }).click();
    await page.locator('.kb-document').getByRole('button', { name: '删除', exact: true }).click();
    expect(calls.filter((call) => call.method === 'DELETE')).toHaveLength(0);
    await page.getByRole('button', { name: '删除文档', exact: true }).click();
    await expect.poll(() => calls.filter((call) => call.method === 'DELETE').length).toBe(1);
    expect(calls.find((call) => call.method === 'DELETE').query).toEqual({ key: 'doc-1', confirm: 'true' });
});

test('向量库字段来自描述符；保存只发送当前类型字段', async ({ page }) => {
    const calls = await boot(page);
    await page.locator('.kb-tabbar [data-tab="vector"]').click();
    await page.locator('.kb-config > summary').first().click();
    await page.getByLabel('向量库类型', { exact: true }).selectOption('cloud');
    await expect(page.getByLabel('数据库令牌', { exact: true })).toHaveAttribute('type', 'password');
    await page.getByLabel('Endpoint', { exact: true }).fill('https://vector.example');
    await page.getByLabel('数据库令牌', { exact: true }).fill('test-token');
    await page.getByLabel('区域', { exact: true }).selectOption('us');
    await page.getByRole('button', { name: '保存向量库', exact: true }).click();
    await page.getByRole('button', { name: '切换并保存', exact: true }).click();
    await expect.poll(() => calls.some((call) => call.path === API + '/store' && call.method === 'PUT')).toBe(true);
    expect(calls.find((call) => call.path === API + '/store' && call.method === 'PUT').body).toEqual({ type: 'cloud', url: 'https://vector.example', options: { database: 'test-token', region: 'us' } });
});

test('中文知识库直接创建；存储名预览只在向量轨；发现并认领已有集合', async ({ page }) => {
    const calls = await boot(page, '/#knowledge', {
        ['POST ' + API + '/bases/name-preview']: { physicalName: 'glados_project_123' },
        [API + '/store/discover']: [{ physicalName: 'external_docs', suggestedKbId: '外部文档', dimension: 1024, hasSentinel: true }],
        ['POST ' + API + '/bases/adopt']: { kbId: '外部文档' },
    });
    // 本地轨只问名称：存储名是内部细节，连预览请求都不该发。
    await page.getByRole('button', { name: '新建知识库', exact: true }).click();
    await page.getByRole('textbox', { name: '知识库名称', exact: true }).fill('开发手册');
    await expect(page.getByRole('dialog')).not.toContainText('实际存储名');
    // 原生 append() 会把 null 变成文字 "null"，这里连它一起锁住。
    await expect(page.getByRole('dialog')).not.toContainText('null');
    await page.getByRole('button', { name: '创建知识库', exact: true }).click();
    await expect.poll(() => calls.some((call) => call.path === API + '/bases' && call.method === 'POST')).toBe(true);
    expect(calls.find((call) => call.path === API + '/bases' && call.method === 'POST').body).toEqual({ name: '开发手册', alias: '', backend: 'local' });
    expect(calls.some((call) => call.path === API + '/bases/name-preview')).toBe(false);
    // 向量轨仍保留存储名预览：物理集合名是用户要看的。
    await page.locator('.kb-tabbar [data-tab="vector"]').click();
    await page.getByRole('button', { name: '新建向量知识库', exact: true }).click();
    await page.getByRole('textbox', { name: '知识库名称', exact: true }).fill('开发手册');
    await expect(page.getByRole('dialog')).toContainText('实际存储名：glados_project_123');
    await page.getByRole('button', { name: '关闭', exact: true }).click();
    // 认领已有集合属于连接层操作，展开配置后使用。
    await page.locator('.kb-config > summary').first().click();
    await page.getByRole('button', { name: '发现已有集合', exact: true }).click();
    await expect(page.getByRole('dialog')).toContainText('external_docs');
    await page.getByRole('button', { name: '认领集合', exact: true }).click();
    await expect.poll(() => calls.some((call) => call.path.endsWith('/adopt'))).toBe(true);
    expect(calls.find((call) => call.path.endsWith('/adopt')).body).toEqual({ physicalName: 'external_docs', kbId: '外部文档' });
});

test('本地导入直接入库：冲突就地确认替换，部分失败不显示为成功', async ({ page }) => {
    let attempts = 0;
    const calls = await boot(page, '/#knowledge', { ['POST ' + API + '/bases/项目资料/ingest']: async (route) => {
        attempts++;
        if (attempts === 1) return route.fulfill({ status: 409, contentType: 'application/json', body: JSON.stringify({ error: '同一文档的内容已变化', code: 'document_conflict' }) });
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ success: false, status: 'partial', message: '请运行一致性检查', chunks: 1 }) });
    } });
    await expect(page.locator('.kb-document')).toBeVisible();
    // 本地轨不再有入库弹窗：拖进来就直接排队开始。
    await page.locator('.kb-pane').evaluate((el) => {
        const transfer = new DataTransfer();
        transfer.items.add(new File(['这是更新的文档内容'], 'guide.md', { type: 'text/markdown' }));
        el.dispatchEvent(new DragEvent('drop', { bubbles: true, cancelable: true, dataTransfer: transfer }));
    });
    await expect(page.locator('.kb-progress')).toContainText('需要确认替换');
    expect(attempts).toBe(1);
    const first = calls.find((call) => call.path.endsWith('/ingest'));
    // 来源范围是自动展开的，用户没有填过任何东西。
    expect(first.body.source).toEqual({ kind: 'browser_file', scopeId: 'scope-1', relativePath: 'guide.md' });
    expect(first.body.mode).toBe('append');
    await page.getByRole('button', { name: '替换', exact: true }).click();
    await expect(page.locator('.kb-progress')).toContainText('部分完成，需一致性检查');
    expect(calls.filter((call) => call.path.endsWith('/ingest'))[1].body.mode).toBe('replace');
    expect(calls.filter((call) => call.path.endsWith('/ingest'))).toHaveLength(2);
});

test('本地轨只留导入入口，连接的加密导出/导入切到向量轨才出现', async ({ page }) => {
    await boot(page);
    // 本地索引没有任何外部连接可迁移，导出/导入配置在这里没有意义。
    await expect(page.getByRole('button', { name: '加密导出连接', exact: true })).toHaveCount(0);
    await expect(page.getByRole('button', { name: '导入配置', exact: true })).toHaveCount(0);
    // 导入入口只在知识库详情里出现一次，页头不重复。
    await expect(page.getByRole('button', { name: '导入文件', exact: true })).toHaveCount(1);
    await page.locator('.kb-tabbar [data-tab="vector"]').click();
    await expect(page.getByRole('button', { name: '加密导出连接', exact: true })).toBeVisible();
    await expect(page.getByRole('button', { name: '导入配置', exact: true })).toBeVisible();
    await expect(page.getByRole('button', { name: '导入文件', exact: true })).toHaveCount(0);
});

test('拖入文件直接进入当前本地知识库的入库队列', async ({ page }) => {
    const calls = await boot(page);
    await expect(page.locator('.kb-document')).toBeVisible();
    await page.locator('.kb-pane').evaluate((el) => {
        const transfer = new DataTransfer();
        transfer.items.add(new File(['# 会议纪要\n结论如下'], 'note.md', { type: 'text/markdown' }));
        el.dispatchEvent(new DragEvent('dragenter', { bubbles: true, cancelable: true, dataTransfer: transfer }));
        el.dispatchEvent(new DragEvent('drop', { bubbles: true, cancelable: true, dataTransfer: transfer }));
    });
    await expect(page.locator('.kb-progress')).toContainText('note.md');
    await expect.poll(() => calls.some((call) => call.path.endsWith('/ingest'))).toBe(true);
    expect(calls.find((call) => call.path.endsWith('/ingest')).body.source).toEqual({ kind: 'browser_file', scopeId: 'scope-1', relativePath: 'note.md' });
    await expect(page.locator('.kb-progress')).toContainText('已导入 1 个文件');
});

test('导入文件按钮走同一条路径；拖放非文本文件只提示不弹窗', async ({ page }) => {
    await boot(page);
    const chooser = page.waitForEvent('filechooser');
    await page.getByRole('button', { name: '导入文件', exact: true }).click();
    await (await chooser).setFiles({ name: 'memo.txt', mimeType: 'text/plain', buffer: Buffer.from('备忘：周五评审') });
    await expect(page.locator('.kb-progress')).toContainText('memo.txt');
    await expect(page.getByRole('dialog')).toHaveCount(0);
    await page.getByRole('button', { name: '关闭', exact: true }).click();
    await expect(page.locator('.kb-progress')).toHaveCount(0);
    await page.locator('.kb-pane').evaluate((el) => {
        const transfer = new DataTransfer();
        transfer.items.add(new File(['not-text'], 'picture.png', { type: 'image/png' }));
        el.dispatchEvent(new DragEvent('drop', { bubbles: true, cancelable: true, dataTransfer: transfer }));
    });
    await expect(page.locator('.toast-host')).toContainText('只支持');
    await expect(page.getByRole('dialog')).toHaveCount(0);
});

test('导入文件夹走系统目录选择，选中后同样直接入库', async ({ page }) => {
    const calls = await boot(page);
    const dir = await fs.mkdtemp(path.join(os.tmpdir(), 'kb-folder-'));
    await fs.writeFile(path.join(dir, 'guide.md'), '目录里的文档');
    try {
        const chooserPromise = page.waitForEvent('filechooser');
        await page.getByRole('button', { name: '导入文件夹', exact: true }).click();
        const chooser = await chooserPromise;
        // 目录选择靠 webkitdirectory；相对路径由浏览器补在 webkitRelativePath 上。
        expect(await chooser.element().getAttribute('webkitdirectory')).not.toBeNull();
        await chooser.setFiles(dir);
        await expect(page.locator('.kb-progress')).toContainText('guide.md');
        const ingest = calls.find((call) => call.path.endsWith('/ingest'));
        expect(ingest.body.source.relativePath).toBe(path.basename(dir) + '/guide.md');
    } finally { await fs.rm(dir, { recursive: true, force: true }); }
});

test('导入完成后左栏的文件数同步刷新，切 Tab 回来也不会退回去', async ({ page }) => {
    let documentCount = 1;
    await boot(page, '/#knowledge', {
        [API + '/bases']: (route) => route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify([{ kbId: '项目资料', backend: 'local', documentCount, chunkCount: 2 }]) }),
        ['POST ' + API + '/bases/项目资料/ingest']: (route) => {
            documentCount = 15;
            return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, status: 'created', chunks: 1 }) });
        },
    });
    const count = page.locator('.kb-base .small.muted');
    await expect(count).toHaveText('1 个文件');
    await page.locator('.kb-pane').evaluate((el) => {
        const transfer = new DataTransfer();
        transfer.items.add(new File(['# 说明'], 'readme.md', { type: 'text/markdown' }));
        el.dispatchEvent(new DragEvent('drop', { bubbles: true, cancelable: true, dataTransfer: transfer }));
    });
    await expect(page.locator('.kb-progress')).toContainText('已导入 1 个文件');
    // 导完 14 个文件左栏还写「1 个文件」，用户会以为没成功。
    await expect(count).toHaveText('15 个文件');
    await page.locator('.kb-tabbar [data-tab="vector"]').click();
    await page.locator('.kb-tabbar [data-tab="local"]').click();
    await expect(count).toHaveText('15 个文件');
});

test('本地轨的「粘贴文本」只问标题和正文，保存后关闭弹窗', async ({ page }) => {
    const calls = await boot(page);
    await expect(page.locator('.kb-document')).toBeVisible();
    await page.getByRole('button', { name: '粘贴文本', exact: true }).click();
    const dialog = page.getByRole('dialog');
    await expect(dialog).toContainText('粘贴文本 · 项目资料');
    // 这条路径上不再有来源范围、队列、暂停：只剩标题和正文两个输入。
    await expect(dialog.getByRole('textbox')).toHaveCount(2);
    await dialog.getByRole('textbox', { name: '文档标题', exact: true }).fill('周会结论');
    await dialog.getByRole('textbox', { name: '文档正文', exact: true }).fill('1. 排期不变\n2. 下周灰度');
    await dialog.getByRole('button', { name: '存入知识库', exact: true }).click();
    await expect.poll(() => calls.some((call) => call.path.endsWith('/ingest'))).toBe(true);
    expect(calls.find((call) => call.path.endsWith('/ingest')).body).toEqual({ title: '周会结论', text: '1. 排期不变\n2. 下周灰度' });
    await expect(page.getByRole('dialog')).toHaveCount(0);
});

test('粘贴文本不填正文时给出提示且不提交', async ({ page }) => {
    const calls = await boot(page);
    await page.getByRole('button', { name: '粘贴文本', exact: true }).click();
    const dialog = page.getByRole('dialog');
    await dialog.getByRole('button', { name: '存入知识库', exact: true }).click();
    await expect(dialog).toContainText('请粘贴文档正文');
    expect(calls.some((call) => call.path.endsWith('/ingest'))).toBe(false);
});

test('导出采用 2.6.x text 协议，下载为密文，关闭即清除一次性口令', async ({ page }) => {
    const calls = await boot(page, '/#settings?tab=share', { 'POST /api/config/share/export': { success: true, text: CIPHER, password: PASSWORD, passwordGenerated: true, filename: 'test.gladoss', warnings: [] } });
    await page.getByRole('button', { name: '加密导出', exact: true }).click();
    await page.getByLabel('测试提供商', { exact: true }).check();
    await page.getByLabel('包含 API Key 等敏感凭据', { exact: true }).check();
    await page.getByRole('button', { name: '加密并导出', exact: true }).click();
    await expect(page.getByRole('textbox', { name: '自动生成的口令', exact: true })).toHaveValue(PASSWORD);
    expect(calls.find((call) => call.path.endsWith('/share/export')).body).toEqual({ confirm: true, selection: { providers: ['demo'], models: [], knowledgeBase: [], environment: false }, includesSecrets: true, label: null, password: null });
    const downloadPromise = page.waitForEvent('download');
    await page.getByRole('button', { name: '下载 .gladoss 文件', exact: true }).click();
    const download = await downloadPromise;
    expect(download.suggestedFilename()).toBe('test.gladoss');
    expect(await fs.readFile(await download.path(), 'utf8')).toBe(CIPHER);
    await page.getByRole('button', { name: '关闭', exact: true }).click();
    await expect(page.getByRole('dialog')).toHaveCount(0);
    expect(await page.evaluate(() => JSON.stringify({ local: { ...localStorage }, session: { ...sessionStorage } }))).not.toContain(PASSWORD);
    expect(await page.locator('body').textContent()).not.toContain(PASSWORD);
});

test('导入先预览；冲突默认跳过；改名、修订号与明确确认原样提交', async ({ page }) => {
    const calls = await boot(page, '/#settings?tab=share', {
        'POST /api/config/share/inspect': preview(),
        'POST /api/config/share/import': { success: true, summary: { providersAdded: 1, modelsAdded: 1 } },
    });
    await page.getByRole('button', { name: '导入配置', exact: true }).click();
    await page.getByLabel('选择加密配置文件', { exact: true }).setInputFiles({ name: 'settings.gladoss', mimeType: 'application/json', buffer: Buffer.from(CIPHER) });
    await expect(page.getByRole('textbox', { name: '待导入的加密配置文本', exact: true })).toHaveValue(CIPHER);
    await page.getByRole('textbox', { name: '解密口令', exact: true }).fill(PASSWORD);
    await page.getByRole('button', { name: '解密并预览', exact: true }).click();
    const select = page.getByRole('combobox', { name: 'demo的导入方式', exact: true });
    await expect(select).toHaveValue('skip');
    expect(calls.some((call) => call.path.endsWith('/share/import'))).toBe(false);
    await select.selectOption('rename');
    await page.getByRole('textbox', { name: 'demo的新名称', exact: true }).fill('demo-imported');
    await page.getByRole('button', { name: '确认导入', exact: true }).click();
    await expect(page.getByRole('dialog')).toContainText('配置导入完成');
    expect(calls.find((call) => call.path.endsWith('/share/import')).body).toEqual({ shareText: CIPHER.trim(), password: PASSWORD, expectedConfigRevision: 7, decisions: { 'provider:demo': 'rename:demo-imported', 'model:demo-model': 'skip', 'kb.store': 'skip' }, confirm: true });
});

test('导入预览支持一键覆盖本机和一键保留本机', async ({ page }) => {
    const calls = await boot(page, '/#settings?tab=share', {
        'POST /api/config/share/inspect': preview(),
        'POST /api/config/share/import': { success: true, summary: {} },
    });
    await page.getByRole('button', { name: '导入配置', exact: true }).click();
    await page.getByRole('textbox', { name: '待导入的加密配置文本', exact: true }).fill(CIPHER);
    await page.getByRole('textbox', { name: '解密口令', exact: true }).fill(PASSWORD);
    await page.getByRole('button', { name: '解密并预览', exact: true }).click();
    await page.getByRole('button', { name: '一键覆盖本机', exact: true }).click();
    await expect(page.getByRole('combobox', { name: 'demo的导入方式', exact: true })).toHaveValue('overwrite');
    await expect(page.getByRole('combobox', { name: 'demo-model的导入方式', exact: true })).toHaveValue('skip');
    await page.getByRole('button', { name: '一键保留本机', exact: true }).click();
    await expect(page.getByRole('combobox', { name: 'demo的导入方式', exact: true })).toHaveValue('skip');
    await page.getByRole('button', { name: '确认导入', exact: true }).click();
    expect(calls.find((call) => call.path.endsWith('/share/import')).body.decisions['provider:demo']).toBe('skip');
});

test('设置页可以拖入 gladoss 文件并进入导入预览', async ({ page }) => {
    await boot(page, '/#settings?tab=share');
    await page.evaluate((cipher) => {
        const dataTransfer = new DataTransfer();
        dataTransfer.items.add(new File([cipher], 'dragged.gladoss', { type: 'application/octet-stream' }));
        document.dispatchEvent(new DragEvent('drop', { bubbles: true, cancelable: true, dataTransfer }));
    }, CIPHER);
    await expect(page.getByRole('dialog')).toContainText('已识别拖入的配置文件：dragged.gladoss');
    await expect(page.getByRole('textbox', { name: '待导入的加密配置文本', exact: true })).toHaveValue(CIPHER);
});

test('设置页兼容原生拖放仅提供 dataTransfer.items 的 gladoss 文件', async ({ page }) => {
    await boot(page, '/#settings?tab=share');
    await page.evaluate((cipher) => {
        const file = new File([cipher], 'items-only.gladoss', { type: 'application/octet-stream' });
        const event = new DragEvent('drop', { bubbles: true, cancelable: true });
        Object.defineProperty(event, 'dataTransfer', {
            configurable: true,
            value: { files: [], items: [{ kind: 'file', getAsFile: () => file }] },
        });
        document.dispatchEvent(event);
    }, CIPHER);
    await expect(page.getByRole('dialog')).toContainText('已识别拖入的配置文件：items-only.gladoss');
    await expect(page.getByRole('textbox', { name: '待导入的加密配置文本', exact: true })).toHaveValue(CIPHER);
});

test('错误口令不写入配置；配置修订冲突可重新预览', async ({ page }) => {
    let inspectCount = 0;
    const calls = await boot(page, '/#settings?tab=share', {
        'POST /api/config/share/inspect': async (route) => {
            inspectCount++;
            return route.fulfill({ status: inspectCount === 1 ? 400 : 200, contentType: 'application/json', body: JSON.stringify(inspectCount === 1 ? { error: '口令错误或内容被篡改' } : preview({ configRevision: inspectCount + 5 })) });
        },
        'POST /api/config/share/import': async (route) => route.fulfill({ status: 409, contentType: 'application/json', body: JSON.stringify({ error: '配置已变化' }) }),
    });
    await page.getByRole('button', { name: '导入配置', exact: true }).click();
    await page.getByRole('textbox', { name: '待导入的加密配置文本', exact: true }).fill(CIPHER);
    await page.getByRole('textbox', { name: '解密口令', exact: true }).fill('wrong');
    await page.getByRole('button', { name: '解密并预览', exact: true }).click();
    await expect(page.getByRole('dialog')).toContainText('口令错误或内容被篡改');
    expect(calls.some((call) => call.path.endsWith('/share/import'))).toBe(false);
    await page.getByRole('textbox', { name: '解密口令', exact: true }).fill(PASSWORD);
    await page.getByRole('button', { name: '解密并预览', exact: true }).click();
    await page.getByRole('button', { name: '确认导入', exact: true }).click();
    await expect(page.getByRole('dialog')).toContainText('配置已变化');
    await page.getByRole('button', { name: '重新预览', exact: true }).click();
    await expect.poll(() => inspectCount).toBe(3);
});

for (const theme of ['light', 'dark']) {
    test(`知识库 ${theme} 在 900px 宽度无横向溢出`, async ({ page }) => {
        await page.setViewportSize({ width: 900, height: 900 });
        await boot(page);
        await page.evaluate((value) => Desk.theme.apply(value), theme);
        await expect(page.locator('.kb-document')).toBeVisible();
        const noOverflow = async () => {
            expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
            expect(await page.locator('.kb-page .page-body').evaluate((el) => el.scrollWidth > el.clientWidth + 1)).toBe(false);
        };
        await noOverflow();
        await page.screenshot({ path: `test-results/desktop-knowledge-${theme}.png`, fullPage: true });
        // 向量轨的配置区是双列网格，展开后同样不能撑破窗口。
        await page.locator('.kb-tabbar [data-tab="vector"]').click();
        await page.locator('.kb-config > summary').first().click();
        await noOverflow();
    });
}

test('导入中停止保留待处理文件，继续时不重复提交已完成项', async ({ page }) => {
    let release;
    const gate = new Promise((resolve) => { release = resolve; });
    let count = 0;
    const calls = await boot(page, '/#knowledge', { ['POST ' + API + '/bases/项目资料/ingest']: async (route) => {
        count++; if (count === 1) await gate;
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, status: 'created', chunks: 1 }) });
    } });
    await expect(page.locator('.kb-document')).toBeVisible();
    await page.locator('.kb-pane').evaluate((el) => {
        const transfer = new DataTransfer();
        for (const name of ['first.md', 'second.md']) transfer.items.add(new File(['文档正文'], name, { type: 'text/markdown' }));
        el.dispatchEvent(new DragEvent('drop', { bubbles: true, cancelable: true, dataTransfer: transfer }));
    });
    await expect.poll(() => count).toBe(1);
    await page.getByRole('button', { name: '停止', exact: true }).click();
    release();
    await expect(page.locator('.kb-queue-state').first()).toHaveText('已入库');
    await expect(page.locator('.kb-queue-state').nth(1)).toHaveText('待入库');
    expect(count).toBe(1);
    await page.getByRole('button', { name: '继续导入', exact: true }).click();
    await expect(page.locator('.kb-queue-state').nth(1)).toHaveText('已入库');
    await expect(page.getByRole('button', { name: '继续导入', exact: true })).toHaveCount(0);
    expect(calls.filter((call) => call.path.endsWith('/ingest')).map((call) => call.body.source.relativePath)).toEqual(['first.md', 'second.md']);
});

test('停止后关闭导入进度，未处理文件不再提交', async ({ page }) => {
    let release;
    const gate = new Promise((resolve) => { release = resolve; });
    let count = 0;
    await boot(page, '/#knowledge', { ['POST ' + API + '/bases/项目资料/ingest']: async (route) => {
        count++; await gate;
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, status: 'created', chunks: 1 }) });
    } });
    await expect(page.locator('.kb-document')).toBeVisible();
    await page.locator('.kb-pane').evaluate((el) => {
        const transfer = new DataTransfer();
        for (const name of ['first.md', 'second.md']) transfer.items.add(new File(['文档正文'], name, { type: 'text/markdown' }));
        el.dispatchEvent(new DragEvent('drop', { bubbles: true, cancelable: true, dataTransfer: transfer }));
    });
    await expect.poll(() => count).toBe(1);
    await page.getByRole('button', { name: '停止', exact: true }).click();
    release();
    await expect(page.getByRole('button', { name: '继续导入', exact: true })).toBeVisible();
    await page.getByRole('button', { name: '关闭', exact: true }).click();
    await expect(page.locator('.kb-progress')).toHaveCount(0);
    await expect(page.locator('.kb-document')).toBeVisible();
    expect(count).toBe(1);
});

test('未启用语义检索时只给配置指引；配置就绪后可运行一致性检查', async ({ page }) => {
    let ready = false;
    const calls = await boot(page, '/#knowledge', {
        // usable 是"知识库功能开关"，与向量配置无关：本地轨任何时候都能用。
        [API + '/status']: async (route) => route.fulfill({
            status: 200, contentType: 'application/json',
            body: JSON.stringify({ storeConfigured: ready, embeddingConfigured: ready, usable: true, vectorReady: ready, agentToolRegistered: true }),
        }),
        ['POST ' + API + '/sync-check/run']: { healthy: false, issueCount: 1, stats: [], issues: [{ kbId: '项目资料', detail: '索引记录缺失' }] },
    });
    // 本地轨不受向量配置影响：默认就是本地知识库，建库入口始终可用。
    await expect(page.getByRole('tab', { name: /本地知识库/ })).toHaveAttribute('aria-selected', 'true');
    await expect(page.getByRole('button', { name: '新建知识库', exact: true })).toBeEnabled();
    expect(calls.some((call) => call.path === API + '/bases')).toBe(true);
    // 向量轨未就绪：只给配置指引，不列空列表，配置区默认展开。
    await page.locator('.kb-tabbar [data-tab="vector"]').click();
    await expect(page.locator('.kb-pane')).toContainText('语义检索尚未启用');
    await expect(page.locator('.kb-config').first()).toHaveAttribute('open');
    await expect(page.locator('.kb-layout')).toHaveCount(0);
    ready = true;
    await page.getByRole('button', { name: '刷新', exact: true }).click();
    await page.getByText('向量索引一致性检查', { exact: true }).click();
    await page.getByRole('button', { name: '立即检查', exact: true }).click();
    await expect(page.locator('.kb-page')).toContainText('索引记录缺失');
});

test('未选择导出项或口令过短时不提交；知识库导出入口预选两项连接配置', async ({ page }) => {
    const calls = await boot(page);
    // 连接导出属于向量轨：本地轨页头只有导入入口。
    await page.locator('.kb-tabbar [data-tab="vector"]').click();
    await page.getByRole('button', { name: '加密导出连接', exact: true }).click();
    await expect(page.getByLabel('向量库连接配置', { exact: true })).toBeChecked();
    await expect(page.getByLabel('向量化模型配置', { exact: true })).toBeChecked();
    await page.getByLabel('向量库连接配置', { exact: true }).uncheck();
    await page.getByLabel('向量化模型配置', { exact: true }).uncheck();
    await page.getByRole('button', { name: '加密并导出', exact: true }).click();
    await expect(page.getByRole('dialog')).toContainText('请至少选择一项配置');
    await page.getByLabel('向量库连接配置', { exact: true }).check();
    await page.getByRole('textbox', { name: '导出口令', exact: true }).fill('short');
    await page.getByRole('button', { name: '加密并导出', exact: true }).click();
    expect(calls.some((call) => call.path.endsWith('/share/export'))).toBe(false);
});

test('配置分享支持全选、环境配置和可见的 16 位口令提示；任务不出现在主导航', async ({ page }) => {
    const calls = await boot(page, '/#settings?tab=share');
    expect(await page.locator('#nav .nav-item[data-page="tasks"]').count()).toBe(0);
    await page.getByRole('button', { name: '加密导出', exact: true }).click();
    await expect(page.getByRole('heading', { name: '模型配置', exact: true })).toBeVisible();
    await expect(page.getByRole('heading', { name: '向量库配置', exact: true })).toBeVisible();
    await expect(page.getByRole('heading', { name: '环境配置', exact: true })).toBeVisible();
    await page.getByLabel('全选所有配置项', { exact: true }).check();
    await expect(page.getByLabel('测试提供商', { exact: true })).toBeChecked();
    await expect(page.getByLabel('环境配置（压缩、主动检查、安全审计、更新源等）', { exact: true })).toBeChecked();
    const password = page.getByRole('textbox', { name: '导出口令', exact: true });
    await password.fill('123456789012345');
    await expect(page.getByRole('dialog')).toContainText('当前 15/16');
    await page.getByRole('button', { name: '加密并导出', exact: true }).click();
    expect(calls.some((call) => call.path.endsWith('/share/export'))).toBe(false);
});

test('导出加密期间显示进度并保持按钮禁用', async ({ page }) => {
    let release;
    const pending = new Promise((resolve) => { release = resolve; });
    const calls = await boot(page, '/#settings?tab=share', {
        'POST /api/config/share/export': async (route) => {
            await pending;
            await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, text: CIPHER, password: PASSWORD, passwordGenerated: true, filename: 'test.gladoss', warnings: [] }) });
        },
    });
    await page.getByRole('button', { name: '加密导出', exact: true }).click();
    await page.getByLabel('测试提供商', { exact: true }).check();
    const submit = page.getByRole('button', { name: '加密并导出', exact: true });
    await submit.click();
    await expect(page.locator('[data-role="share-export-progress"]')).toHaveText('正在加密配置，请稍候…');
    await expect(submit).toBeDisabled();
    expect(calls.filter((call) => call.path.endsWith('/share/export'))).toHaveLength(1);
    release();
    await expect(page.getByRole('textbox', { name: '自动生成的口令', exact: true })).toHaveValue(PASSWORD);
});


test('知识库整体检索弹窗不会把可选的文档提示渲染成 null', async ({ page }) => {
    await boot(page, '/#knowledge', { ['POST ' + API + '/bases/项目资料/search']: [] });
    await page.getByRole('button', { name: '检索测试', exact: true }).click();
    const dialog = page.getByRole('dialog');
    expect(await dialog.innerText()).not.toMatch(/null|undefined|\[object/);
    await dialog.getByRole('textbox', { name: '检索问题', exact: true }).fill('配置模型的方法');
    await dialog.getByRole('button', { name: '开始检索', exact: true }).click();
    await expect(dialog).toContainText('找到 0 个相关分段');
    expect(await dialog.innerText()).not.toContain('null');
});
