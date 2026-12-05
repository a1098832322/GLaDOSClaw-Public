const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

/**
 * 配置加密分享的前端主流程（设计 §6.4 / §7.5 / §12.4）。
 *
 * 这些用例只验证"浏览器侧契约"：
 *   1. 导出弹层把勾选项原样交给后端加密接口，且明文 Key 从不进入请求体；
 *   2. 后端返回的一次性口令只在结果页显示一次，可复制、可下载；
 *   3. 导入先预览（不改配置）、错误口令显示固定文案，确认后才调用 import；
 *   4. 知识的分享入口与 provider 卡片入口都能打开弹层。
 *
 * 加密本身由 Java 单测与 share-decrypt.spec.js 的跨端向量覆盖，这里不解密。
 */

const SHARE_TEXT = 'GLADOS-SHARE\nformat: 1\npayloadId: test-id\n';

function provider(name, apiKey) {
    return {
        name,
        displayName: name.toUpperCase(),
        apiBase: 'https://' + name + '.example/v1',
        apiKey,
        authorized: Boolean(apiKey)
    };
}

const PROVIDERS = [
    provider('openai', 'sk-live-openai-secret-value'),
    provider('local', '')
];

const MODELS = [
    { name: 'gpt-4o', provider: 'openai', model: 'gpt-4o', authorized: true, maxContextSize: 128000 },
    { name: 'local-llm', provider: 'local', model: 'qwen3', authorized: true, maxContextSize: 32000 }
];

function exportResult(overrides = {}) {
    return Object.assign({
        success: true,
        text: SHARE_TEXT,
        filename: 'glados-share-20261019.gladoss',
        password: 'AAAAA-BBBBB-CCCCC-DDDDD',
        passwordGenerated: true,
        includesSecrets: true,
        warnings: []
    }, overrides);
}

function previewResult(overrides = {}) {
    return Object.assign({
        success: true,
        label: '给同事的 OpenAI',
        createdAt: '2026-10-19T10:00:00Z',
        includesSecrets: true,
        configRevision: 7,
        providers: [{
            name: 'openai', status: 'new', hasSecret: true,
            apiKeyMasked: 'sk-l****alue', needsCredential: false, modelCount: 1
        }],
        models: [{ id: 'gpt-4o', provider: 'openai', status: 'new' }],
        knowledgeBase: {
            store: { status: 'new', type: 'qdrant', url: 'http://127.0.0.1:6333' },
            embedding: { status: 'new', model: 'bge-m3' }
        },
        warnings: []
    }, overrides);
}

async function bootModelsPage(page, routes = {}) {
    await installApiFixtures(page, Object.assign({
        '/api/providers': PROVIDERS,
        '/api/models': MODELS
    }, routes));
    // 关闭首启引导，避免欢迎卡遮挡"更多"菜单
    await page.addInitScript(() => {
        try {
            localStorage.setItem('glados_embedded_guide_v1', JSON.stringify({
                owner: { enabled: false, hasChoice: true, dismissed: true, started: true, completed: [] }
            }));
        } catch (error) { /* localStorage 不可用时忽略 */ }
    });
    await page.goto('/');
    await page.evaluate(() => { window.location.hash = '#models'; });
    await expect(page.locator('#providersGrid .provider-card').first()).toBeVisible();
}

/** 记录分享接口收到的请求体，并返回指定响应。 */
async function stubShareApi(page, responses) {
    const calls = { export: [], inspect: [], import: [] };
    for (const endpoint of Object.keys(calls)) {
        await page.route(`**/api/config/share/${endpoint}`, async route => {
            const request = route.request();
            calls[endpoint].push({
                method: request.method(),
                body: request.postDataJSON()
            });
            const response = responses[endpoint];
            if (typeof response === 'function') return response(route, calls[endpoint]);
            return route.fulfill({
                status: 200,
                contentType: 'application/json',
                body: JSON.stringify(response)
            });
        });
    }
    return calls;
}

test.describe('配置加密分享', () => {
    test('导出：勾选的提供商原样提交，明文 Key 不进入请求', async ({ page }) => {
        await bootModelsPage(page);
        const calls = await stubShareApi(page, { export: exportResult() });

        await page.locator('#shareConfigBtn').click();
        await expect(page.locator('#shareDialogTitle')).toHaveText('分享配置');
        // 默认不预选任何提供商；勾选 openai
        await page.locator('input[name="shareProvider"][value="openai"]').check();
        await page.locator('#shareExportGo').click();

        await expect(page.locator('#sharePasswordValue')).toHaveText('AAAAA-BBBBB-CCCCC-DDDDD');
        expect(calls.export).toHaveLength(1);
        const body = calls.export[0].body;
        expect(body.confirm).toBe(true);
        expect(body.selection.providers).toEqual(['openai']);
        expect(body.selection.knowledgeBase).toEqual([]);
        expect(body.includesSecrets).toBe(true);
        // 明文密钥不能出现在发往加密接口的请求体里
        expect(JSON.stringify(body)).not.toContain('sk-live-openai-secret-value');
        // 结果页不应回显 Key
        await expect(page.locator('#shareDialogBody')).not.toContainText('sk-live-openai-secret-value');
    });

    test('导出：自定义口令少于 16 位时前端直接拦截', async ({ page }) => {
        await bootModelsPage(page);
        const calls = await stubShareApi(page, { export: exportResult() });

        await page.locator('#shareConfigBtn').click();
        await page.locator('input[name="shareProvider"][value="openai"]').check();
        await page.locator('#shareCustomPassword').fill('short-pass');
        await page.locator('#shareExportGo').click();

        await expect(page.locator('#shareDialogError')).toContainText('至少需要 16');
        expect(calls.export).toHaveLength(0);
    });

    test('导出：未勾选任何内容时不发请求', async ({ page }) => {
        await bootModelsPage(page);
        const calls = await stubShareApi(page, { export: exportResult() });

        await page.locator('#shareConfigBtn').click();
        await page.locator('#shareExportGo').click();

        await expect(page.locator('#shareDialogError')).toContainText('至少勾选一项');
        expect(calls.export).toHaveLength(0);
    });

    test('导出：结果页可以下载 .gladoss，内容与后端返回的密文一致', async ({ page }) => {
        await bootModelsPage(page);
        await stubShareApi(page, { export: exportResult() });

        await page.locator('#shareConfigBtn').click();
        await page.locator('input[name="shareProvider"][value="openai"]').check();
        await page.locator('#shareExportGo').click();
        await expect(page.locator('#shareDownload')).toBeVisible();

        const downloadPromise = page.waitForEvent('download');
        await page.locator('#shareDownload').click();
        const download = await downloadPromise;
        expect(download.suggestedFilename()).toBe('glados-share-20261019.gladoss');
        const stream = await download.createReadStream();
        const chunks = [];
        for await (const chunk of stream) chunks.push(chunk);
        expect(Buffer.concat(chunks).toString('utf8')).toBe(SHARE_TEXT);
    });

    test('provider 卡片「更多」菜单可直达该提供商的分享弹层', async ({ page }) => {
        await bootModelsPage(page);
        const calls = await stubShareApi(page, { export: exportResult({ providers: ['local'] }) });

        const card = page.locator('.provider-card[data-provider="local"]');
        await card.locator('.provider-more > button').click();
        await card.locator('[data-app-action="shareProvider"]').click();

        await expect(page.locator('#shareDialogTitle')).toHaveText('分享配置');
        await expect(page.locator('input[name="shareProvider"][value="local"]')).toBeChecked();
        await expect(page.locator('input[name="shareProvider"][value="openai"]')).not.toBeChecked();
        await page.locator('#shareExportGo').click();
        await expect(page.locator('#sharePasswordValue')).toBeVisible();
        expect(calls.export[0].body.selection.providers).toEqual(['local']);
    });

    test('导入：错误口令显示固定文案，不进入预览', async ({ page }) => {
        await bootModelsPage(page);
        const calls = await stubShareApi(page, {
            inspect: (route) => route.fulfill({
                status: 400,
                contentType: 'application/json',
                body: JSON.stringify({
                    success: false,
                    error: '口令错误，或文件已损坏/被篡改',
                    code: 'SHARE_PASSWORD_WRONG'
                })
            })
        });

        await page.locator('#shareImportBtn').click();
        await page.locator('#shareImportText').fill(SHARE_TEXT);
        await page.locator('#shareImportPassword').fill('wrong-password');
        await page.locator('#shareImportPreview').click();

        await expect(page.locator('#shareDialogError')).toHaveText('口令错误，或文件已损坏/被篡改');
        await expect(page.locator('#shareImportApply')).toHaveCount(0);
        expect(calls.inspect).toHaveLength(1);
        expect(calls.inspect[0].body.shareText).toBe(SHARE_TEXT.trim());
    });

    test('导入：先预览再确认，conflict 默认 skip 并带 configRevision', async ({ page }) => {
        await bootModelsPage(page, {
            '/api/providers': [provider('openai', 'sk-local'), provider('local', '')]
        });
        const calls = await stubShareApi(page, {
            inspect: previewResult(),
            import: { success: true, summary: { providersAdded: 0, providersUpdated: 0, modelsAdded: 0 } }
        });

        await page.locator('#shareImportBtn').click();
        await page.locator('#shareImportText').fill(SHARE_TEXT);
        await page.locator('#shareImportPassword').fill('correct-horse-battery');
        await page.locator('#shareImportPreview').click();

        await expect(page.locator('#shareDialogTitle')).toHaveText('导入配置 · 预览');
        // 预览里只出现掩码，不出现明文
        await expect(page.locator('#shareDialogBody')).toContainText('sk-l****alue');
        await expect(page.locator('#shareDialogBody')).not.toContainText('sk-remote-secret');
        // 冲突项默认 skip
        await expect(page.locator('[data-share-decision="provider:openai"]')).toHaveValue('skip');

        await page.locator('#shareImportApply').click();

        await expect(page.locator('#shareOverlay')).toHaveCount(0);
        expect(calls.import).toHaveLength(1);
        const body = calls.import[0].body;
        expect(body.confirm).toBe(true);
        expect(body.expectedConfigRevision).toBe(7);
        expect(body.decisions['provider:openai']).toBe('skip');
        expect(body.decisions['model:gpt-4o']).toBe('skip');
        expect(body.decisions['kb.store']).toBe('skip');
        expect(body.decisions['kb.embedding']).toBe('skip');
        // 导入成功后刷新列表
        await expect(page.locator('#providersGrid .provider-card')).toHaveCount(2);
    });

    test('知识库页的连接配置入口打开同一导出弹层并预选向量库', async ({ page }) => {
        await installApiFixtures(page, {
            '/api/knowledge-base/status': {
                ready: true,
                store: { configured: true },
                embedding: { configured: true }
            },
            '/api/knowledge-base/bases': { bases: [] },
            '/api/knowledge-base/store': {
                configured: true,
                type: 'qdrant',
                url: 'http://127.0.0.1:6333',
                collectionPrefix: 'glados_'
            },
            '/api/knowledge-base/embedding': {
                configured: true, baseUrl: 'http://127.0.0.1:11434/v1',
                model: 'bge-m3', dimension: 1024
            }
        });
        await page.addInitScript(() => {
            try {
                localStorage.setItem('glados_embedded_guide_v1', JSON.stringify({
                    owner: { enabled: false, hasChoice: true, dismissed: true, started: true, completed: [] }
                }));
            } catch (error) { /* ignore */ }
        });
        await page.goto('/');
        await page.evaluate(() => { window.location.hash = '#knowledge-base'; });
        await expect(page.locator('#page-knowledge-base')).toHaveClass(/active/);
        // 连接配置面板默认折叠
        await page.locator('#kbConfigToggle').click();
        const kbShareBtn = page.locator('#kbShareConfigBtn');
        await expect(kbShareBtn).toBeVisible();

        const calls = await stubShareApi(page, { export: exportResult() });
        await kbShareBtn.click();
        await expect(page.locator('input[name="shareKb"][value="store"]')).toBeChecked();
        await expect(page.locator('input[name="shareKb"][value="embedding"]')).toBeChecked();
        await page.locator('#shareExportGo').click();
        await expect(page.locator('#sharePasswordValue')).toBeVisible();
        expect(calls.export[0].body.selection.knowledgeBase.sort()).toEqual(['embedding', 'store']);
    });

    test('Esc 关闭弹层后一次性口令不再留在 DOM 中', async ({ page }) => {
        await bootModelsPage(page);
        await stubShareApi(page, { export: exportResult() });

        await page.locator('#shareConfigBtn').click();
        await page.locator('input[name="shareProvider"][value="openai"]').check();
        await page.locator('#shareExportGo').click();
        await expect(page.locator('#sharePasswordValue')).toBeVisible();

        await page.keyboard.press('Escape');
        await expect(page.locator('#shareOverlay')).toHaveCount(0);
        await expect(page.locator('body')).not.toContainText('AAAAA-BBBBB-CCCCC-DDDDD');
    });
});
