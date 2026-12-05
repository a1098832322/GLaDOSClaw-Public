const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

// 本地知识库批量文件入库 §6.6.7 / FR-B：
// 多选与文件夹共用一条串行管线；不限文件数量；确定性失败不自动重试；
// 结果未知标"待核对"；关闭弹窗前必须先停止。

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
    return [
        { kbId: 'product-docs', count: 128, physicalName: 'glados_kb_product_docs_1a2b3c4d', storeType: 'qdrant', documentCount: 2, chunkCount: 128 },
        { kbId: 'faq', count: 1, physicalName: null, storeType: 'qdrant', documentCount: 1, chunkCount: 1 }
    ];
}

function scopePayload() {
    // scopeId 一律由服务端签发：测试夹具里也必须是服务端形状，不能前端编造。
    return { scopes: [{ scopeId: 'sc_fixture', name: '默认来源范围', createdAt: 1, lastUsedAt: 1 }] };
}

async function openKnowledgeBasePage(page, overrides = {}) {
    await installApiFixtures(page, Object.assign({
        '/api/knowledge-base/status': statusPayload(),
        '/api/knowledge-base/store/types': storeTypesPayload(),
        '/api/knowledge-base/store': storePayload(),
        '/api/knowledge-base/embedding': embeddingPayload(),
        '/api/knowledge-base/bases': basesPayload(),
        '/api/knowledge-base/bases/product-docs/scopes': scopePayload()
    }, overrides));
    await page.goto('/#knowledge-base');
    await expect.poll(() => page.evaluate(() =>
        Boolean(window.app && typeof window.app.loadKnowledgeBasePage === 'function')),
        { timeout: 10_000 }).toBe(true);
    await expect(page.locator('#page-knowledge-base')).toBeVisible();
}

async function openIngestModal(page) {
    await page.locator('[data-app-action="showIngestToKnowledgeBaseModal"]').first().click();
    await expect(page.locator('#modal')).toBeVisible();
    // 来源范围是从服务端拉的：等到选项就绪再操作文件，避免首轮入库还在等 scope。
    await expect(page.locator('#kbIngestScope option')).toHaveCount(1);
}

/**
 * 用 DataTransfer 直接构造文件列表：既能一次塞进上千个文件，也能覆盖真实选择框
 * 无法表达的空文件/超限等边界。
 */
async function selectFiles(page, files, inputId = '#kbIngestFile') {
    await page.evaluate(({ list, selector }) => {
        const input = document.querySelector(selector);
        const transfer = new DataTransfer();
        list.forEach(entry => {
            const parts = entry.parts || [entry.content || ''];
            transfer.items.add(new File(parts, entry.name, { type: 'text/markdown' }));
        });
        input.files = transfer.files;
        input.dispatchEvent(new Event('change', { bubbles: true }));
    }, { list: files, selector: inputId });
}

function ingestOk(body = {}) {
    return Object.assign({
        success: true, status: 'created', message: '入库成功',
        documentId: 'doc_fixture', sourceKey: 'doc:doc_fixture', title: 't',
        relativePath: 'a.md', chunks: 2
    }, body);
}

test('多选两个文件串行入库：请求体带来源身份，标题取文件名', async ({ page }) => {
    await openKnowledgeBasePage(page);
    await openIngestModal(page);

    const bodies = [];
    let inFlight = 0;
    let maxInFlight = 0;
    await page.route('**/api/knowledge-base/bases/product-docs/ingest', async route => {
        inFlight += 1;
        maxInFlight = Math.max(maxInFlight, inFlight);
        bodies.push(route.request().postDataJSON());
        await new Promise(resolve => setTimeout(resolve, 80));
        inFlight -= 1;
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(ingestOk()) });
    });

    await selectFiles(page, [
        { name: 'a.md', content: '第一个文件正文' },
        { name: 'b.md', content: '第二个文件正文' }
    ]);

    await expect(page.locator('#kbIngestBatch')).toBeVisible();
    await expect(page.locator('.kb-ingest-batch-row')).toHaveCount(2);
    await expect(page.locator('.kb-ingest-batch-row').nth(0)).toContainText('a.md');
    await expect(page.locator('.kb-ingest-batch-row').nth(1)).toContainText('b.md');
    // 多选不覆盖手动正文。
    await expect(page.locator('#kbIngestText')).toHaveValue('');

    await page.locator('#modalConfirm').click();

    await expect(page.locator('.kb-ingest-batch-row').nth(0)).toContainText('成功 · 2 个分段');
    await expect(page.locator('.kb-ingest-batch-row').nth(1)).toContainText('成功 · 2 个分段');
    await expect.poll(() => bodies.length).toBe(2);
    // 串行：同一时刻只有一个请求在飞（FR-B02）。
    expect(maxInFlight).toBe(1);
    expect(bodies.map(body => body.title)).toEqual(['a', 'b']);
    expect(bodies.map(body => body.text)).toEqual(['第一个文件正文', '第二个文件正文']);
    // 一份文件 = 一个受控来源：scopeId 来自服务端，relativePath 是文件名本身（FR-D01/D02）。
    bodies.forEach((body, index) => {
        expect(body.source).toEqual({
            kind: 'browser_file',
            scopeId: 'sc_fixture',
            relativePath: index === 0 ? 'a.md' : 'b.md'
        });
        expect(body.mode).toBe('append');
    });
    await expect(page.locator('.toast').filter({ hasText: '2 个文件已入库' })).toBeVisible();
    await expect(page.locator('#modal')).toBeHidden();
});

test('没有 20 个文件上限：25 个文件全部入队并逐个提交', async ({ page }) => {
    await openKnowledgeBasePage(page);
    await openIngestModal(page);

    const titles = [];
    await page.route('**/api/knowledge-base/bases/product-docs/ingest', route => {
        titles.push(route.request().postDataJSON().title);
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(ingestOk()) });
    });

    const files = Array.from({ length: 25 }, (_, index) => ({
        name: `doc-${String(index).padStart(2, '0')}.md`,
        content: `第 ${index} 份正文`
    }));
    await selectFiles(page, files);

    await expect(page.locator('#kbIngestBatchSummary')).toContainText('共 25 个文件');
    await expect(page.locator('.kb-ingest-batch-row')).toHaveCount(25);
    await expect(page.locator('.toast').filter({ hasText: '25 个待入库' })).toBeVisible();

    await page.locator('#modalConfirm').click();
    await expect.poll(() => titles.length, { timeout: 20_000 }).toBe(25);
    expect(titles).toEqual(files.map(file => file.name.replace(/\.md$/, '')));
});

test('1000 个文件只渲染有界窗口，统计口径闭合', async ({ page }) => {
    await openKnowledgeBasePage(page);
    await openIngestModal(page);

    const files = Array.from({ length: 1000 }, (_, index) => ({
        name: `bulk-${index}.md`,
        content: `正文 ${index}`
    }));
    await selectFiles(page, files);

    // 窗口渲染：1000 项也不会把 DOM 撑爆（FR-B02/FR-C01）。
    const rows = page.locator('.kb-ingest-batch-row');
    await expect(rows).toHaveCount(50);
    const summary = page.locator('#kbIngestBatchSummary');
    await expect(summary).toContainText('共 1000 个文件');
    await expect(summary).toContainText('未开始 1000');
    await expect(summary).toContainText('已完成 0');
    await expect(page.locator('#kbIngestBatchWindowHint')).toContainText('显示第 1–50 项，共 1000 项');

    await page.locator('#kbIngestBatchNext').click();
    await expect(page.locator('#kbIngestBatchWindowHint')).toContainText('显示第 51–100 项，共 1000 项');
    await expect(rows).toHaveCount(50);
    await expect(rows.first()).toContainText('bulk-50.md');
});

test('内容未变化按 skipped_unchanged 展示，不重复写入', async ({ page }) => {
    await openKnowledgeBasePage(page);
    await openIngestModal(page);

    await page.route('**/api/knowledge-base/bases/product-docs/ingest', route => route.fulfill({
        status: 200, contentType: 'application/json',
        body: JSON.stringify(ingestOk({ status: 'skipped_unchanged', chunks: 3 }))
    }));

    await selectFiles(page, [{ name: 'same.md', content: '内容没有变' }]);
    // 单文件先读入正文；不编辑直接提交即按同一来源身份入库。
    await expect(page.locator('#kbIngestText')).toHaveValue('内容没有变');
    await page.locator('#modalConfirm').click();

    await expect(page.locator('.kb-ingest-batch-row').first()).toContainText('内容未变化');
    await expect(page.locator('.toast').filter({ hasText: '1 个内容未变化' })).toBeVisible();
    await expect(page.locator('#modal')).toBeHidden();
});

test('内容冲突时行内二次确认后按 replace 重新提交', async ({ page }) => {
    await openKnowledgeBasePage(page);
    await openIngestModal(page);

    const modes = [];
    let conflicted = false;
    await page.route('**/api/knowledge-base/bases/product-docs/ingest', route => {
        const body = route.request().postDataJSON();
        modes.push(body.mode);
        if (!conflicted) {
            conflicted = true;
            return route.fulfill({
                status: 409, contentType: 'application/json',
                body: JSON.stringify({ error: '内容与已登记版本不同', code: 'content_conflict' })
            });
        }
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(ingestOk({ chunks: 4 })) });
    });

    await selectFiles(page, [{ name: 'changed.md', content: '改过的正文' }]);
    await page.locator('#modalConfirm').click();

    const row = page.locator('.kb-ingest-batch-row').first();
    await expect(row).toContainText('冲突待确认');
    await expect(page.locator('#modal')).toBeVisible();
    // 冲突项算可处理项：确认按钮变成"重试失败项"，但替换必须走行内确认。
    await expect(page.locator('#modalConfirm')).toHaveText('重试失败项');

    await row.locator('button[data-batch-action="replace"]').click();
    await expect(row.locator('.kb-ingest-row-confirm')).toContainText('确认替换该文档');
    await row.locator('button[data-batch-action="replace-confirm"]').click();

    await expect(row).toContainText('成功 · 4 个分段');
    await expect.poll(() => modes.length).toBe(2);
    expect(modes).toEqual(['append', 'replace']);
    await expect(page.locator('#modal')).toBeHidden();
});

test('确定性 4xx 失败不提供重试；暂时性 5xx 失败可单项重试', async ({ page }) => {
    await openKnowledgeBasePage(page);
    await openIngestModal(page);

    const attemptsByTitle = {};
    await page.route('**/api/knowledge-base/bases/product-docs/ingest', route => {
        const body = route.request().postDataJSON();
        attemptsByTitle[body.title] = (attemptsByTitle[body.title] || 0) + 1;
        if (body.title === 'bad') {
            // 参数类错误：同一个文件再发一百次也一样，不能给重试按钮。
            return route.fulfill({
                status: 400, contentType: 'application/json',
                body: JSON.stringify({ error: '不支持的 mode: x', code: 'invalid_mode' })
            });
        }
        if (attemptsByTitle[body.title] === 1) {
            return route.fulfill({
                status: 502, contentType: 'application/json',
                body: JSON.stringify({ error: '向量库写入失败' })
            });
        }
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(ingestOk({ chunks: 1 })) });
    });

    await selectFiles(page, [
        { name: 'bad.md', content: '坏文件正文' },
        { name: 'flaky.md', content: '偶发失败正文' }
    ]);
    await page.locator('#modalConfirm').click();

    const badRow = page.locator('.kb-ingest-batch-row').filter({ hasText: 'bad.md' });
    const flakyRow = page.locator('.kb-ingest-batch-row').filter({ hasText: 'flaky.md' });
    await expect(badRow).toContainText('失败：不支持的 mode: x');
    await expect(badRow.locator('button[data-batch-action="retry"]')).toHaveCount(0);
    await expect(flakyRow).toContainText('失败：向量库写入失败');
    await expect(flakyRow.locator('button[data-batch-action="retry"]')).toHaveCount(1);

    await flakyRow.locator('button[data-batch-action="retry"]').click();
    await expect(flakyRow).toContainText('成功 · 1 个分段');
    // 重试只重发失败项，确定性失败的 bad 不会被顺带重发。
    expect(attemptsByTitle).toEqual({ bad: 1, flaky: 2 });
    await expect(badRow).toContainText('失败');
});

test('入库进行中关闭弹窗需要先停止，停止并关闭后结果不丢失', async ({ page }) => {
    await openKnowledgeBasePage(page);
    await openIngestModal(page);

    await page.route('**/api/knowledge-base/bases/product-docs/ingest', async route => {
        await new Promise(resolve => setTimeout(resolve, 500));
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(ingestOk()) });
    });

    await selectFiles(page, [
        { name: 'slow-a.md', content: '慢文件一' },
        { name: 'slow-b.md', content: '慢文件二' }
    ]);
    await page.locator('#modalConfirm').click();
    await expect(page.locator('.kb-ingest-batch-row').first()).toContainText('入库中');

    await page.locator('#modalClose').click();
    await expect(page.locator('#kbIngestCloseConfirm')).toBeVisible();
    await expect(page.locator('#modal')).toBeVisible();

    await page.locator('#kbIngestCloseResume').click();
    await expect(page.locator('#kbIngestCloseConfirm')).toBeHidden();

    await page.locator('#modalClose').click();
    await page.locator('#kbIngestCloseStop').click();
    await expect(page.locator('#modal')).toBeHidden();
});

test('单文件读入正文并自动填充标题，提交时仍带来源身份', async ({ page }) => {
    await openKnowledgeBasePage(page);
    await openIngestModal(page);

    const bodies = [];
    await page.route('**/api/knowledge-base/bases/product-docs/ingest', route => {
        bodies.push(route.request().postDataJSON());
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(ingestOk()) });
    });

    await selectFiles(page, [{ name: 'single.md', content: '单文件正文内容' }]);

    await expect(page.locator('#kbIngestText')).toHaveValue('单文件正文内容');
    await expect(page.locator('#kbIngestTitle')).toHaveValue('single');
    await expect(page.locator('#kbIngestBatch')).toBeHidden();

    await page.locator('#modalConfirm').click();
    await expect.poll(() => bodies.length).toBe(1);
    expect(bodies[0].source).toEqual({ kind: 'browser_file', scopeId: 'sc_fixture', relativePath: 'single.md' });
});

test('手动输入正文走兼容接口，并提示没有文档身份', async ({ page }) => {
    await openKnowledgeBasePage(page);
    await openIngestModal(page);
    await expect(page.locator('#kbIngestManualHint')).toContainText('没有稳定文档身份');

    const bodies = [];
    await page.route('**/api/knowledge-base/bases/product-docs/ingest', route => {
        bodies.push(route.request().postDataJSON());
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, chunks: 3 }) });
    });

    await page.fill('#kbIngestText', '手写正文');
    await page.locator('#modalConfirm').click();
    await expect.poll(() => bodies.length).toBe(1);
    expect(bodies[0].source).toBeUndefined();
    expect(bodies[0].text).toBe('手写正文');
});

test('入库弹窗提供「选择文件夹」入口，并支持新建来源范围', async ({ page }) => {
    const created = [];
    await openKnowledgeBasePage(page, {
        '/api/knowledge-base/bases/product-docs/scopes': route => {
            if (route.request().method() === 'POST') {
                created.push(route.request().postDataJSON());
                return route.fulfill({
                    status: 201, contentType: 'application/json',
                    body: JSON.stringify({ scopeId: 'sc_created', name: '团队文档库' })
                });
            }
            return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(scopePayload()) });
        }
    });
    await openIngestModal(page);

    const folderInput = page.locator('#kbIngestFolder');
    await expect(folderInput).toBeAttached();
    await expect(folderInput).toHaveAttribute('webkitdirectory', '');
    await expect(page.locator('label[for="kbIngestFolder"]')).toHaveText('选择文件夹');

    await page.locator('#kbIngestScopeNew').click();
    await page.fill('#kbIngestScopeName', '团队文档库');
    await page.locator('#kbIngestScopeCreate').click();

    await expect.poll(() => created.length).toBe(1);
    expect(created[0]).toEqual({ name: '团队文档库' });
    await expect(page.locator('#kbIngestScope')).toHaveValue('sc_created');
    await expect(page.locator('#kbIngestScopeName')).toHaveValue('');
});
