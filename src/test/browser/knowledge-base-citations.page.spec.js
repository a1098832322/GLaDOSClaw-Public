const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

// 知识库数字引用协议：正文中的 [n] 在含参考来源段落时渲染为右上角标。

function statusPayload(overrides = {}) {
    return Object.assign({
        storeConfigured: true,
        embeddingConfigured: true,
        usable: true,
        agentToolRegistered: true
    }, overrides);
}

function storePayload(overrides = {}) {
    return Object.assign({
        type: 'qdrant', url: 'http://127.0.0.1:6333', apiKey: '', collectionPrefix: 'glados_', configured: true, options: {}
    }, overrides);
}

function storeTypesPayload() {
    return [{
        type: 'qdrant',
        displayName: 'Qdrant',
        group: 'SELF_HOSTED',
        fields: [
            { key: 'url', label: 'URL', kind: 'URL', required: true, help: '例如 http://127.0.0.1:6333' },
            { key: 'apiKey', label: 'API Key', kind: 'SECRET', required: false },
            { key: 'collectionPrefix', label: '集合前缀', kind: 'TEXT', required: false, defaultValue: 'glados_' }
        ],
        capabilities: { scroll: true, discover: true, readAfterWrite: true, maxBatchSize: 100, maxTopK: 1000, maxDimension: 65536 }
    }];
}

function embeddingPayload(overrides = {}) {
    return Object.assign({
        protocol: 'openai-compatible', baseUrl: 'https://api.openai.com/v1', apiKey: '',
        model: 'text-embedding-3-small', dimension: 1536, configured: true
    }, overrides);
}

function basesPayload() {
    return [{ kbId: 'product-docs', count: 128 }];
}

async function openKnowledgeBasePage(page, overrides = {}) {
    await installApiFixtures(page, Object.assign({
        '/api/knowledge-base/status': statusPayload(),
        '/api/knowledge-base/store/types': storeTypesPayload(),
        '/api/knowledge-base/store': storePayload(),
        '/api/knowledge-base/embedding': embeddingPayload(),
        '/api/knowledge-base/bases': basesPayload()
    }, overrides));
    await page.goto('/#knowledge-base');
    await expect.poll(() => page.evaluate(() =>
        Boolean(window.app && typeof window.app.loadKnowledgeBasePage === 'function')),
        { timeout: 10_000 }).toBe(true);
    await expect(page.locator('#page-knowledge-base')).toBeVisible();
}

async function renderMarkdown(page, text) {
    return page.evaluate(value => window.app.renderChatMarkdown(value), text);
}

test('含参考来源时正文 [n] 渲染为右上角标', async ({ page }) => {
    await openKnowledgeBasePage(page);
    const html = await renderMarkdown(page,
        '结论。[1][2]\n\n**参考来源**\n\n1. kb › A\n2. kb › B');

    expect(html).toContain('<sup class="kb-citation-ref">[1]</sup>');
    expect(html).toContain('<sup class="kb-citation-ref">[2]</sup>');
    // 文末编号列表本身保持原样，不产生嵌套上标。
    expect(html).toContain('kb › A');
});

test('无参考来源段落时普通 [1] 不转换', async ({ page }) => {
    await openKnowledgeBasePage(page);
    const html = await renderMarkdown(page, '数组下标 [1] 与 [2] 只是普通文本。');

    expect(html).not.toContain('kb-citation-ref');
    expect(html).toContain('[1]');
});

test('代码围栏内的 [1] 不转换', async ({ page }) => {
    await openKnowledgeBasePage(page);
    const html = await renderMarkdown(page,
        '```\nconst first = [1];\n```\n\n**参考来源**\n\n1. kb › A');

    expect(html).not.toContain('<sup class="kb-citation-ref">[1]</sup>');
    expect(html).toContain('[1]');
});
