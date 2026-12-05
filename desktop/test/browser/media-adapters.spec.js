const { test, expect } = require('@playwright/test');
const imagePack = { schemaVersion: 1, id: 'test-image', name: '通用图片接口', kind: 'http', version: '1.0.0', operations: { generate: {
    name: '生成图片', mediaType: 'image', tasks: ['t2i', 'i2i'], parameters: { prompt: { type: 'string', required: true }, count: { title: '数量', type: 'integer', min: 1, max: 3, defaultValue: 1 }, strength: { title: '强度', type: 'number', min: 0, max: 1, defaultValue: 0.5 } }, inputs: { referenceImages: { min: 0, max: 1 } }, submit: { id: 'submit', path: '/images' } } } };
const videoPack = { ...imagePack, id: 'test-video', name: '通用视频接口', operations: { generate: { name: '生成视频', mediaType: 'video', tasks: ['t2v', 'i2v'], parameters: { prompt: { type: 'string', required: true }, duration: { title: '时长秒数', type: 'integer', min: 2, max: 20, defaultValue: 5 }, quality: { title: '质量', type: 'enum', values: ['fast', 'high'], defaultValue: 'fast' } }, inputs: { firstFrame: { min: 0, max: 1 } }, submit: { id: 'submit', path: '/videos' } } } };
const binding = pack => ({ id: pack.id, operation: 'generate', snapshot: structuredClone(pack) });
const field = (dialog, label) => dialog.locator('.field', { hasText: label }).locator('input').first();
async function start(page, settings = false) {
    const state = { calls: [], errors: [], packs: [structuredClone(imagePack), structuredClone(videoPack)], providers: [{ name: 'alpha', authorized: true, apiBase: 'https://example.test', mediaAdapterId: imagePack.id }], models: [
        { name: 'text', type: 'text', provider: 'alpha', model: 'text-id', authorized: true },
        { name: 'image', type: 'image', provider: 'alpha', model: 'image-id', authorized: true, imageCapabilities: ['t2i', 'i2i'], imageProtocol: 'media_adapter', mediaAdapter: binding(imagePack), costPerImage: 0 },
        { name: 'video', type: 'video', provider: 'alpha', model: 'video-id', authorized: true, videoCapabilities: ['t2v', 'i2v'], videoProtocol: 'media_adapter', videoInputMode: 'none', mediaAdapter: binding(videoPack), costPerSecond: 0 },
    ] };
    page.on('pageerror', e => state.errors.push(e.message));
    await page.addInitScript(() => {
        localStorage.setItem('deskApiBase', location.origin);
        window.glaDOS = { platform: 'darwin', getPrefs: async () => ({ prefs: { theme: 'dark', onboardingDone: true, notifications: {} } }), getAuthStatus: async () => ({ authenticated: true, authEnabled: false }), getBackendStatus: async () => ({ state: 'running' }), onPrefsChanged() {}, onBackendStateChange() {}, onWindowFocus() {}, onDeepLink() {}, rendererReady() {} };
    });
    await page.route('**/api/**', route => {
        const req = route.request(), uri = decodeURIComponent(new URL(req.url()).pathname), method = req.method();
        const body = req.postData() ? req.postDataJSON() : null;
        state.calls.push({ uri, method, body });
        if (uri === '/api/models/media-adapters/validate') return route.fulfill({ json: { ok: true, package: body, networkSent: false } });
        if (uri === '/api/models/image/probe' && method === 'POST') return route.fulfill({ json: { ok: true, checkMode: 'configuration', message: '适配配置检查通过；该适配包未声明连通检查，未发起生成' } });
        if (uri === '/api/models/media-adapters' && method === 'POST') state.packs.push(body);
        if (uri === '/api/models' && method === 'POST') state.models.push({ ...body, authorized: true });
        let data = { '/api/models/media-adapters': { packages: state.packs }, '/api/models': state.models, '/api/providers': state.providers,
            '/api/config/model': { model: 'text' }, '/api/config/agent': {}, '/api/sessions': [{ key: 'web:main', firstMessage: '媒体' }], '/api/sessions/web:main': [], '/api/security/approvals': [], '/api/subagents': [], '/api/agents': { agents: [] },
        }[uri] || {};
        if (uri === '/api/image/tasks' || uri === '/api/video/tasks') data = method === 'POST' ? { taskId: 'task-' + state.calls.length, status: 'FAILED', errorMessage: 'fixture finished' } : { tasks: [] };
        return route.fulfill({ json: data });
    });
    await page.goto('/#/chat?session=web%3Amain');
    if (settings) { await page.evaluate(() => Desk.nav('settings', { tab: 'model' })); await expect(page.locator('.set-prov')).toHaveCount(1); }
    page.adapterState = state; return state;
}
test.afterEach(async ({ page }) => expect(page.adapterState?.errors || []).toEqual([]));

test('supplier shortcuts bind a media adapter without legacy JSON setup', async ({ page }) => {
    const state = await start(page, true);
    await page.getByRole('button', { name: '接入生图', exact: true }).click();
    let dialog = page.getByRole('dialog');
    await expect(dialog.getByLabel('媒体适配包', { exact: true })).toHaveValue('test-image');
    await expect(dialog.getByLabel('图片异步执行配置 JSON')).toBeHidden();
    await field(dialog, '模型 ID').fill('reseller-image');
    await dialog.getByRole('button', { name: '保存', exact: true }).click();
    await expect.poll(() => state.calls.find(c => c.uri === '/api/models' && c.method === 'POST')?.body).toMatchObject({ model: 'reseller-image', type: 'image', mediaAdapter: { id: 'test-image', operation: 'generate' } });
    await page.getByRole('button', { name: '接入视频', exact: true }).click();
    dialog = page.getByRole('dialog');
    await expect(dialog.getByLabel('媒体适配包', { exact: true })).toHaveValue('test-video');
    await field(dialog, '模型 ID').fill('reseller-video');
    await dialog.getByRole('button', { name: '保存', exact: true }).click();
    await expect.poll(() => state.calls.filter(c => c.uri === '/api/models' && c.method === 'POST').length).toBe(2);
    expect(state.calls.filter(c => c.uri === '/api/models' && c.method === 'POST')[1].body).toMatchObject({ type: 'video', mediaAdapter: { id: 'test-video', operation: 'generate' } });
});

test('adapter import and provider connection entry points are reachable', async ({ page }) => {
    const state = await start(page, true);
    await page.getByRole('button', { name: '导入适配包', exact: true }).click();
    const pack = { ...imagePack, id: 'imported', name: '导入的接口' };
    await page.getByLabel('适配包内容').fill(JSON.stringify(pack));
    await page.getByRole('dialog').getByRole('button', { name: '检查配置' }).click();
    await expect(page.getByRole('dialog').getByRole('status')).toContainText('结构检查通过');
    expect(state.calls.some(c => c.uri === '/api/image/tasks' && c.method === 'POST')).toBe(false);
    await page.getByRole('dialog').getByRole('button', { name: '导入', exact: true }).click();
    await expect(page.getByRole('dialog')).toHaveCount(0);
    await page.locator('.set-prov-head').getByRole('button', { name: '编辑', exact: true }).click();
    await expect(field(page.getByRole('dialog'), 'API 地址')).toBeVisible();
    await page.getByLabel('默认媒体适配包', { exact: true }).selectOption('imported');
    await page.getByRole('dialog').getByRole('button', { name: '保存', exact: true }).click();
    await expect.poll(() => state.calls.find(c => c.uri === '/api/providers/alpha' && c.method === 'PUT')?.body).toMatchObject({ mediaAdapterId: 'imported' });
});

test('model probe keeps the complete result available on hover', async ({ page }) => {
    await start(page, true);
    const row = page.locator('.set-model-row[data-model="image"]');
    const probe = row.locator('.set-probe');
    await row.getByRole('button', { name: '检查配置', exact: true }).click();
    const message = '适配配置检查通过；该适配包未声明连通检查，未发起生成';
    await expect(probe).toHaveText(message);
    await expect(probe).toHaveAttribute('title', message);
    await expect(probe).toHaveAttribute('aria-label', message);
});

test('dynamic parameters preserve numbers and enums in image and video task payloads', async ({ page }) => {
    const state = await start(page);
    await page.getByRole('button', { name: '生图', exact: true }).click();
    await expect(page.getByRole('group', { name: '模型适配参数' })).toBeVisible();
    await expect(page.getByRole('group', { name: '生图参数', exact: true })).toBeHidden();
    await page.getByLabel('强度', { exact: true }).fill('0.8');
    await page.getByLabel('数量', { exact: true }).fill('2');
    await page.getByRole('textbox', { name: '消息输入框' }).fill('生成图片');
    await page.getByRole('button', { name: '发送', exact: true }).click();
    await expect.poll(() => state.calls.find(c => c.uri === '/api/image/tasks' && c.method === 'POST')?.body).toMatchObject({ model: 'image', count: 2, options: { strength: 0.8 } });
    await page.getByRole('button', { name: '视频', exact: true }).click();
    await page.getByLabel('时长秒数').fill('8');
    await page.getByLabel('质量', { exact: true }).selectOption('1');
    await page.getByRole('textbox', { name: '消息输入框' }).fill('生成视频');
    await page.getByRole('button', { name: '发送', exact: true }).click();
    await expect.poll(() => state.calls.find(c => c.uri === '/api/video/tasks' && c.method === 'POST')?.body).toMatchObject({ model: 'video', options: { duration: 8, quality: 'high' } });
});

test('bound model edits show the pinned version until refresh is selected', async ({ page }) => {
    const state = await start(page, true);
    state.packs[0].version = '2.0.0';
    await page.reload();
    await page.evaluate(() => Desk.nav('settings', { tab: 'model' }));
    await page.locator('.set-model-row[data-model="image"]').getByRole('button', { name: '编辑', exact: true }).click();
    const dialog = page.getByRole('dialog');
    await expect(dialog.getByRole('status').filter({ hasText: '支持：' })).toContainText('1.0.0');
    await dialog.getByRole('button', { name: '更新绑定到已安装版本' }).click();
    await expect(dialog.getByRole('status').filter({ hasText: '支持：' })).toContainText('2.0.0');
    await dialog.getByRole('button', { name: '保存', exact: true }).click();
    await expect.poll(() => state.calls.find(c => c.uri === '/api/models/image' && c.method === 'PUT')?.body).toMatchObject({ refreshMediaAdapter: true });
});

test('declared mask material is available and sent with bound image parameters', async ({ page }) => {
    const state = await start(page);
    state.models[1].mediaAdapter.snapshot.operations.generate.inputs.mask = { min: 1, max: 1, mimeTypes: ['image/png'] };
    await page.reload();
    await page.getByRole('button', { name: '生图', exact: true }).click();
    await expect(page.getByRole('group', { name: '遮罩素材' })).toBeVisible();
    const image = { name: 'ref.png', mimeType: 'image/png', buffer: Buffer.from('reference') };
    await page.locator('.chat-composer input[type="file"][multiple]').setInputFiles(image);
    await page.locator('.chat-composer input[accept="image/png,image/jpeg,image/webp"]').setInputFiles({ ...image, name: 'mask.png' });
    await page.getByRole('textbox', { name: '消息输入框' }).fill('编辑图片');
    await page.getByRole('button', { name: '发送', exact: true }).click();
    await expect.poll(() => state.calls.find(c => c.uri === '/api/image/tasks' && c.method === 'POST')?.body).toMatchObject({
        model: 'image', mask: 'data:image/png;base64,cmVmZXJlbmNl', referenceImages: ['data:image/png;base64,cmVmZXJlbmNl'], options: { strength: 0.5 }
    });
});

test('adapter number and enum parameters share one control box', async ({ page }) => {
    await start(page);
    await page.getByRole('button', { name: '视频', exact: true }).click();
    const group = page.getByRole('group', { name: '模型适配参数' });
    const duration = group.getByLabel('时长秒数');
    const quality = group.getByLabel('质量', { exact: true });
    const [a, b] = await Promise.all([duration.boundingBox(), quality.boundingBox()]);
    // 数值走 input、枚举走原生 select，两者必须同高同宽且底边对齐，否则并排看着像两种控件
    expect(Math.round(a.height)).toBe(Math.round(b.height));
    expect(Math.round(a.width)).toBe(Math.round(b.width));
    expect(Math.round(a.y + a.height)).toBe(Math.round(b.y + b.height));
});
