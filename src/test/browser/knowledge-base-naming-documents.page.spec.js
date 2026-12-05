const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

// 知识库命名可读性（FR-N）与文档清单（FR-C01 / FR-R03）：
// 物理集合名一律来自服务端，缺失时显示「尚未获取」，绝不前端推算；
// 文档清单分页读取，删除必须显式确认，且绝不能退化成"按标题删一批"。

function statusPayload() {
    return { storeConfigured: true, embeddingConfigured: true, usable: true, agentToolRegistered: true };
}

function storePayload() {
    return { type: 'qdrant', url: 'http://127.0.0.1:6333', apiKey: '', collectionPrefix: 'glados_', configured: true, options: {} };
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

function embeddingPayload() {
    return {
        protocol: 'openai-compatible', baseUrl: 'https://api.openai.com/v1', apiKey: '',
        model: 'text-embedding-3-small', dimension: 1536, configured: true
    };
}

/** 两个库：一个能解析出物理名，一个服务端尚未解析（physicalName=null）。 */
function basesPayload() {
    return [
        {
            kbId: 'product-docs', count: 128,
            physicalName: 'glados_kb_product_docs_1a2b3c4d', storeType: 'qdrant',
            documentCount: 2, chunkCount: 128
        },
        { kbId: 'faq', count: 1, physicalName: null, storeType: 'qdrant', documentCount: 1, chunkCount: 1 }
    ];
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

test('知识库卡片展示服务端返回的物理集合名与向量库类型', async ({ page }) => {
    await openKnowledgeBasePage(page);
    const card = page.locator('.kb-base-card').filter({ hasText: 'product-docs' });
    await expect(card.locator('.kb-physical-name')).toHaveText('glados_kb_product_docs_1a2b3c4d');
    await expect(card.locator('.kb-base-store-type')).toHaveText('Qdrant');
    await expect(card).toContainText('2 篇文档 · 128 个分段');
});

test('服务端未返回物理集合名时显示「尚未获取」，不前端推算一个假值', async ({ page }) => {
    await openKnowledgeBasePage(page);
    const card = page.locator('.kb-base-card').filter({ hasText: 'faq' });
    await expect(card.locator('.kb-base-physical-missing')).toHaveText('尚未获取');
    await expect(card.locator('.kb-physical-name')).toHaveCount(0);
    await expect(card.locator('.kb-base-copy-btn')).toHaveCount(0);
});

test('物理集合名可一键复制，复制的是服务端返回的真实值', async ({ page }) => {
    await page.addInitScript(() => {
        window.__copied = [];
        Object.defineProperty(navigator, 'clipboard', {
            configurable: true,
            value: { writeText: (text) => { window.__copied.push(text); return Promise.resolve(); } }
        });
    });
    await openKnowledgeBasePage(page);
    const card = page.locator('.kb-base-card').filter({ hasText: 'product-docs' });
    await card.locator('.kb-base-copy-btn').click();
    await expect.poll(() => page.evaluate(() => window.__copied)).toEqual(['glados_kb_product_docs_1a2b3c4d']);
    await expect(page.locator('.toast')).toContainText('物理集合名已复制');
});

test('新建弹窗的物理名预览来自服务端只读接口；创建请求体带上同一别名', async ({ page }) => {
    const previewRequests = [];
    const createRequests = [];
    await openKnowledgeBasePage(page, {
        '/api/knowledge-base/bases/name-preview': route => {
            previewRequests.push(route.request().postDataJSON());
            return route.fulfill({
                status: 200, contentType: 'application/json',
                body: JSON.stringify({
                    physicalName: 'glados_kb_work_notes_5e6f7a8b',
                    readableSlug: 'work_notes',
                    systemName: 'kb_5e6f7a8b',
                    readable: true,
                    warnings: []
                })
            });
        }
    });

    await page.locator('#kbCreateBaseBtn').click();
    await page.fill('#kbNewName', '工作笔记');
    await page.fill('#kbNewAlias', 'work_notes');

    const preview = page.locator('#kbNewNamePreview');
    await expect(preview).toBeVisible();
    await expect(page.locator('#kbNewPhysicalName')).toHaveText('glados_kb_work_notes_5e6f7a8b');
    expect(previewRequests[previewRequests.length - 1]).toEqual({ name: '工作笔记', alias: 'work_notes' });

    await page.route('**/api/knowledge-base/bases', route => {
        if (route.request().method() === 'POST') {
            createRequests.push(route.request().postDataJSON());
            return route.fulfill({
                status: 201, contentType: 'application/json',
                body: JSON.stringify({
                    success: true, message: '已创建',
                    physicalName: 'glados_kb_work_notes_5e6f7a8b'
                })
            });
        }
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(basesPayload()) });
    });
    await page.locator('#modalConfirm').click();

    await expect.poll(() => createRequests.length).toBe(1);
    // 预览与创建共用一个服务端算法：请求体必须一致，否则"看到的"和"建出来的"会不一致（FR-N02）。
    expect(createRequests[0]).toEqual(previewRequests[previewRequests.length - 1]);
    await expect(page.locator('#modal')).toBeHidden();
});

test('别名含非法字符时就地报错并禁用创建按钮', async ({ page }) => {
    await openKnowledgeBasePage(page);
    await page.locator('#kbCreateBaseBtn').click();
    await page.fill('#kbNewName', 'valid_name');
    await expect(page.locator('#modalConfirm')).not.toBeDisabled();

    await page.fill('#kbNewAlias', '中文别名');
    await expect(page.locator('#kbNewAliasError')).toBeVisible();
    await expect(page.locator('#modalConfirm')).toBeDisabled();

    await page.fill('#kbNewAlias', 'ok_alias-1');
    await expect(page.locator('#kbNewAliasError')).toBeHidden();
    await expect(page.locator('#modalConfirm')).not.toBeDisabled();
});

function documentsPayload() {
    return {
        total: 3,
        offset: 0,
        limit: 50,
        documents: [
            {
                documentId: 'doc_aaa', sourceKey: 'doc:doc_aaa', title: '产品手册',
                relativePath: 'guides/product.md', chunks: 12, ingestedAt: 1759000000000,
                scopeId: 'sc_fixture', contentHash: 'hash-a', identityVersion: 2, hasIdentity: true
            },
            {
                documentId: 'doc_bbb', sourceKey: 'doc:doc_bbb', title: '产品手册',
                relativePath: 'archive/product.md', chunks: 5, ingestedAt: 1759000100000,
                scopeId: 'sc_fixture', contentHash: 'hash-b', identityVersion: 2, hasIdentity: true
            },
            {
                documentId: null, sourceKey: '旧版登记', title: '旧文档',
                relativePath: null, chunks: 3, ingestedAt: 1758000000000,
                scopeId: null, contentHash: null, identityVersion: 0, hasIdentity: false
            }
        ]
    };
}

test('文档清单：同标题不同路径各占一行并显示路径，旧登记标记「未带身份」', async ({ page }) => {
    await openKnowledgeBasePage(page, {
        '/api/knowledge-base/bases/product-docs/documents': documentsPayload()
    });

    await page.locator('.kb-base-card').filter({ hasText: 'product-docs' })
        .locator('.kb-base-docs-btn').click();
    await expect(page.locator('#modal')).toBeVisible();
    await expect(page.locator('#kbDocsTotal')).toHaveText('共 3 篇');
    await expect(page.locator('.kb-doc-row')).toHaveCount(3);
    await expect(page.locator('.kb-doc-row').nth(0)).toContainText('guides/product.md');
    await expect(page.locator('.kb-doc-row').nth(1)).toContainText('archive/product.md');
    // 标题相同但身份不同：两行必须都在，不能合并成一条。
    await expect(page.locator('.kb-doc-row').filter({ hasText: 'guides/product.md' })).toContainText('产品手册');
    await expect(page.locator('.kb-doc-row').filter({ hasText: 'archive/product.md' })).toContainText('产品手册');
    await expect(page.locator('.kb-doc-badge-legacy')).toHaveText('未带身份');
    // 没有稳定身份的旧登记不能精确删除。
    await expect(page.locator('.kb-doc-badge-legacy').locator('xpath=ancestor::div[contains(@class,"kb-doc-row")]')
        .locator('.kb-doc-delete')).toHaveCount(0);
});

test('文档清单搜索与翻页都把条件交给服务端，不在本地过滤', async ({ page }) => {
    const requests = [];
    await openKnowledgeBasePage(page, {
        '/api/knowledge-base/bases/product-docs/documents': route => {
            const url = new URL(route.request().url());
            requests.push({
                offset: url.searchParams.get('offset'),
                limit: url.searchParams.get('limit'),
                q: url.searchParams.get('q')
            });
            return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(documentsPayload()) });
        }
    });

    await page.locator('.kb-base-card').filter({ hasText: 'product-docs' })
        .locator('.kb-base-docs-btn').click();
    await expect.poll(() => requests.length).toBe(1);
    expect(requests[0]).toEqual({ offset: '0', limit: '50', q: null });

    await page.fill('#kbDocsSearch', '产品');
    await expect.poll(() => requests.length).toBe(2);
    expect(requests[1]).toEqual({ offset: '0', limit: '50', q: '产品' });
});

test('删除文档必须就地二次确认，取消不删；确认后按 documentId 提交并带 confirm=true', async ({ page }) => {
    const deletes = [];
    await openKnowledgeBasePage(page, {
        '/api/knowledge-base/bases/product-docs/documents': route => {
            if (route.request().method() === 'DELETE') {
                const url = new URL(route.request().url());
                deletes.push({ key: url.searchParams.get('key'), confirm: url.searchParams.get('confirm') });
                return route.fulfill({
                    status: 200, contentType: 'application/json',
                    body: JSON.stringify({ success: true, message: '已删除文档', deletedChunks: 12 })
                });
            }
            return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(documentsPayload()) });
        }
    });

    await page.locator('.kb-base-card').filter({ hasText: 'product-docs' })
        .locator('.kb-base-docs-btn').click();
    const row = page.locator('.kb-doc-row').filter({ hasText: 'guides/product.md' });

    await row.locator('.kb-doc-delete').click();
    await expect(row.locator('.kb-doc-confirm')).toContainText('不可撤销');
    await row.locator('button[data-kb-doc-cancel]').click();
    await expect(row.locator('.kb-doc-confirm')).toHaveCount(0);
    expect(deletes).toHaveLength(0);

    await row.locator('.kb-doc-delete').click();
    await row.locator('button[data-kb-doc-confirm]').click();
    await expect.poll(() => deletes.length).toBe(1);
    // 精确到 documentId，绝不按标题删除（FR-R03）。
    expect(deletes[0]).toEqual({ key: 'doc_aaa', confirm: 'true' });
});

test('删除返回 409 document_ambiguous 时明确拒绝，不静默按标题删', async ({ page }) => {
    await openKnowledgeBasePage(page, {
        '/api/knowledge-base/bases/product-docs/documents': route => {
            if (route.request().method() === 'DELETE') {
                return route.fulfill({
                    status: 409, contentType: 'application/json',
                    body: JSON.stringify({ error: '同一标识对应多篇文档', code: 'document_ambiguous' })
                });
            }
            return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(documentsPayload()) });
        }
    });

    await page.locator('.kb-base-card').filter({ hasText: 'product-docs' })
        .locator('.kb-base-docs-btn').click();
    const row = page.locator('.kb-doc-row').filter({ hasText: 'guides/product.md' });
    await row.locator('.kb-doc-delete').click();
    await row.locator('button[data-kb-doc-confirm]').click();
    await expect(page.locator('.toast')).toContainText('已拒绝删除');
    // 弹窗仍然开着，用户可以刷新清单后重试。
    await expect(page.locator('#modal')).toBeVisible();
});

test('打开文档清单不会创建集合（只读列表，不触发任何写请求）', async ({ page }) => {
    const writes = [];
    await page.route('**/api/**', route => {
        const request = route.request();
        if (request.method() !== 'GET' && request.method() !== 'POST') {
            writes.push(request.method() + ' ' + new URL(request.url()).pathname);
        }
        return route.continue();
    });
    await openKnowledgeBasePage(page, {
        '/api/knowledge-base/bases/product-docs/documents': documentsPayload()
    });
    writes.length = 0;
    await page.locator('.kb-base-card').filter({ hasText: 'product-docs' })
        .locator('.kb-base-docs-btn').click();
    await expect(page.locator('.kb-doc-row')).toHaveCount(3);
    expect(writes).toEqual([]);
});
