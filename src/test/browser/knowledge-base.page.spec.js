const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

// 2.6.x 本地知识库与向量库对接，§6.6 修订设计验收。
// 覆盖：页头标题、就绪状态条、新建弹窗校验、入库/检索/删除弹窗可打开、
// 检索结果展示来源标题/分段序号/百分比相关度、900/1440px 下 light/dark 无横向溢出、
// 1440x900 下配置区按钮完整可见。

function statusPayload(overrides = {}) {
    return Object.assign({
        storeConfigured: true,
        embeddingConfigured: true,
        usable: true,
        // 3.0.x：usable = 知识库功能启用；语义检索另有 vectorReady，两者互相独立。
        vectorReady: true,
        localBaseCount: 1,
        vectorBaseCount: 2,
        agentToolRegistered: true
    }, overrides);
}

function storePayload(overrides = {}) {
    return Object.assign({
        type: 'qdrant', url: 'http://127.0.0.1:6333', apiKey: '', collectionPrefix: 'glados_', configured: true, options: {}
    }, overrides);
}

// 第二个类型：options.* SECRET 字段 + SELECT 字段，readAfterWrite=false，maxTopK<100，discover=false。
// 用于验证字段渲染/能力提示/切换确认条均是描述符驱动，而不是写死 Qdrant。
function secondStoreTypeDescriptor(overrides = {}) {
    return Object.assign({
        type: 'acme-vector',
        displayName: 'Acme 向量云',
        group: 'CLOUD',
        fields: [
            { key: 'url', label: 'Endpoint', kind: 'URL', required: true, help: '云端接入地址' },
            { key: 'options.database', label: '数据库', kind: 'SECRET', required: true },
            { key: 'options.region', label: '区域', kind: 'SELECT', required: true, choices: ['cn-hangzhou', 'us-west'], defaultValue: 'cn-hangzhou' }
        ],
        capabilities: { scroll: false, discover: false, readAfterWrite: false, maxBatchSize: 50, maxTopK: 20, maxDimension: 4096 }
    }, overrides);
}

function storeTypesPayload(overrides = []) {
    return [
        {
            type: 'qdrant',
            displayName: 'Qdrant',
            group: 'SELF_HOSTED',
            fields: [
                { key: 'url', label: 'URL', kind: 'URL', required: true, help: '例如 http://127.0.0.1:6333' },
                { key: 'apiKey', label: 'API Key', kind: 'SECRET', required: false },
                { key: 'collectionPrefix', label: '集合前缀', kind: 'TEXT', required: false, defaultValue: 'glados_' }
            ],
            capabilities: { scroll: true, discover: true, readAfterWrite: true, maxBatchSize: 100, maxTopK: 1000, maxDimension: 65536 }
        },
        secondStoreTypeDescriptor(),
        ...overrides
    ];
}

function embeddingPayload(overrides = {}) {
    return Object.assign({
        protocol: 'openai-compatible', baseUrl: 'https://api.openai.com/v1', apiKey: '',
        model: 'text-embedding-3-small', dimension: 1536, configured: true
    }, overrides);
}

function basesPayload() {
    return [
        { kbId: 'product-docs', count: 128, backend: 'vector' },
        { kbId: 'faq', count: -1, backend: 'vector' },
        // 本地索引库：没有物理集合名，也没有向量库类型，卡片改显示存储方式。
        { kbId: 'notes', count: 12, documentCount: 3, chunkCount: 12, backend: 'local' }
    ];
}

async function installKnowledgeBaseFixtures(page, overrides = {}) {
    await installApiFixtures(page, Object.assign({
        '/api/knowledge-base/status': statusPayload(),
        '/api/knowledge-base/store/types': storeTypesPayload(),
        '/api/knowledge-base/store': storePayload(),
        '/api/knowledge-base/embedding': embeddingPayload(),
        '/api/knowledge-base/bases': basesPayload()
    }, overrides));
}

// 已配置完成时连接配置默认折叠；需要操作字段的旧用例先展开再断言。
async function expandKnowledgeBaseConfig(page) {
    const toggle = page.locator('#kbConfigToggle');
    await expect(toggle).toHaveAttribute('aria-expanded', 'false');
    await toggle.click();
    await expect(toggle).toHaveAttribute('aria-expanded', 'true');
    await expect(page.locator('#kbConfigPanel')).toBeVisible();
}

async function openKnowledgeBasePage(page, overrides, appearance) {
    if (appearance) {
        await page.addInitScript(value => {
            localStorage.setItem('glados_appearance', JSON.stringify(value));
            localStorage.removeItem('glados_theme');
        }, appearance);
    }
    await installKnowledgeBaseFixtures(page, overrides);
    await page.goto('/#knowledge-base');
    await expect.poll(() => page.evaluate(() =>
        Boolean(window.app && typeof window.app.loadKnowledgeBasePage === 'function')),
        { timeout: 10_000 }).toBe(true);
    await expect(page.locator('#page-knowledge-base')).toBeVisible();
}

test('页头标题显示"本地知识库"', async ({ page }) => {
    await openKnowledgeBasePage(page);
    await expect(page.locator('#pageTitle, .top-bar h1, header h1').first()).toContainText('本地知识库');
});

test('就绪状态条展示本地索引/向量库/向量化模型/Agent 工具四项状态', async ({ page }) => {
    await openKnowledgeBasePage(page);
    await expect(page.locator('#kbReadinessLocal')).toContainText('已启用');
    await expect(page.locator('#kbReadinessStore')).toContainText('已配置');
    await expect(page.locator('#kbReadinessEmbedding')).toContainText('已配置');
    await expect(page.locator('#kbReadinessAgentTool')).toContainText('已启用');
});

test('Agent 工具未注册时提示重启后生效', async ({ page }) => {
    await openKnowledgeBasePage(page, {
        '/api/knowledge-base/status': statusPayload({ agentToolRegistered: false })
    });
    await expect(page.locator('#kbReadinessAgentTool')).toContainText('重启');
});

test('向量库/向量化模型未配置时仍可新建本地索引库，向量库选项禁用', async ({ page }) => {
    await openKnowledgeBasePage(page, {
        '/api/knowledge-base/status': statusPayload({
            storeConfigured: false, embeddingConfigured: false, usable: true, vectorReady: false
        }),
        '/api/knowledge-base/store': storePayload({ configured: false, url: '' }),
        '/api/knowledge-base/embedding': embeddingPayload({ configured: false, baseUrl: '', model: '' })
    });
    // 本地索引是默认能力：向量配置缺失不再拦住建库。
    await expect(page.locator('#kbCreateBaseBtn')).not.toBeDisabled();
    // 未配置是中性态而不是错误态，并给出直达配置的入口。
    await expect(page.locator('#kbReadinessStore')).toContainText('未配置');
    await expect(page.locator('#kbReadinessStore')).not.toHaveClass(/is-error/);

    await page.locator('#kbCreateBaseBtn').click();
    await expect(page.locator('#modal')).toBeVisible();
    await expect(page.locator('#kbNewBackend')).toHaveValue('local');
    await expect(page.locator('#kbNewBackend option[value="vector"]')).toBeDisabled();

    await page.locator('#modalCancel').click();
    await page.locator('#kbReadinessStore').getByRole('button', { name: '去配置' }).click();
    await expect(page.locator('#kbStoreField_url')).toBeFocused();
});

test('向量库测试连接失败时就绪条显示连接失败', async ({ page }) => {
    await openKnowledgeBasePage(page);
    await expandKnowledgeBaseConfig(page);
    await page.route('**/api/knowledge-base/store/test', route => route.fulfill({
        status: 502, contentType: 'application/json', body: JSON.stringify({ success: false, error: 'connection refused' })
    }));
    await page.locator('#kbStoreTestBtn').click();
    await expect(page.locator('#kbReadinessStore')).toContainText('连接失败');
    await expect(page.locator('#kbReadinessStore')).toHaveClass(/is-error/);
});

test('知识库列表展示分段数，读取失败的知识库显示"读取失败"', async ({ page }) => {
    await openKnowledgeBasePage(page);
    await expect(page.locator('#kbBasesList')).toContainText('128 个分段');
    await expect(page.locator('#kbBasesList')).toContainText('读取失败');
});

test('本地索引库显示「本地」徽标且不展示物理集合名/向量库类型', async ({ page }) => {
    await openKnowledgeBasePage(page);
    const localCard = page.locator('.kb-base-card', { hasText: 'notes' });
    await expect(localCard.locator('.kb-base-backend')).toContainText('本地');
    await expect(localCard).toContainText('本地索引 · 不调用模型');
    await expect(localCard).not.toContainText('物理集合名');
    // 向量库库保留原来的两行元信息，徽标为「语义」。
    const vectorCard = page.locator('.kb-base-card', { hasText: 'product-docs' });
    await expect(vectorCard.locator('.kb-base-backend')).toContainText('语义');
    await expect(vectorCard).toContainText('物理集合名');
});

test('知识库列表为空时显示空态与新建引导', async ({ page }) => {
    await openKnowledgeBasePage(page, { '/api/knowledge-base/bases': [] });
    await expect(page.locator('#kbBasesList')).toContainText('还没有知识库');
});

test('新建知识库弹窗：非法名称时确认按钮禁用，合法名称后可提交', async ({ page }) => {
    await openKnowledgeBasePage(page);
    await page.locator('#kbCreateBaseBtn').click();
    await expect(page.locator('#modal')).toBeVisible();
    const confirmBtn = page.locator('#modalConfirm');
    await expect(confirmBtn).toBeDisabled();

    await page.fill('#kbNewName', '非法 名称!!');
    await expect(confirmBtn).toBeDisabled();

    await page.fill('#kbNewName', 'valid_name-1');
    await expect(confirmBtn).not.toBeDisabled();

    await page.route('**/api/knowledge-base/bases', route => {
        if (route.request().method() === 'POST') {
            return route.fulfill({ status: 201, contentType: 'application/json', body: JSON.stringify({ success: true, message: '已创建' }) });
        }
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(basesPayload()) });
    });
    await confirmBtn.click();
    await expect(page.locator('#modal')).toBeHidden();
});

test('新建知识库弹窗：后端返回 409 时不关窗、不清空输入', async ({ page }) => {
    await openKnowledgeBasePage(page);
    await page.locator('#kbCreateBaseBtn').click();
    await page.fill('#kbNewName', 'duplicate-kb');

    await page.route('**/api/knowledge-base/bases', route => {
        if (route.request().method() === 'POST') {
            return route.fulfill({ status: 409, contentType: 'application/json', body: JSON.stringify({ error: "知识库 'duplicate-kb' 已存在" }) });
        }
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(basesPayload()) });
    });
    await page.locator('#modalConfirm').click();
    await expect(page.locator('#modal')).toBeVisible();
    await expect(page.locator('#kbNewName')).toHaveValue('duplicate-kb');
    await expect(page.locator('#kbNewNameError')).toContainText('已存在');
});

test('入库弹窗可打开，正文为空时不提交', async ({ page }) => {
    await openKnowledgeBasePage(page);
    await page.locator('[data-app-action="showIngestToKnowledgeBaseModal"]').first().click();
    await expect(page.locator('#modal')).toBeVisible();
    await expect(page.locator('#kbIngestText')).toBeVisible();
    await expect(page.locator('#kbIngestCharCount')).toHaveText('0 字');
});

test('入库弹窗提交成功后提示写入分段数', async ({ page }) => {
    await openKnowledgeBasePage(page);
    await page.locator('[data-app-action="showIngestToKnowledgeBaseModal"]').first().click();
    await page.fill('#kbIngestText', '测试正文内容');

    await page.route('**/api/knowledge-base/bases/product-docs/ingest', route => route.fulfill({
        status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, message: '入库成功', chunks: 3 })
    }));
    await page.locator('#modalConfirm').click();
    await expect(page.locator('.toast')).toContainText('3 个分段');
});

test('检索弹窗展示来源标题、分段序号与百分比相关度', async ({ page }) => {
    await openKnowledgeBasePage(page);
    await page.locator('[data-app-action="showSearchKnowledgeBaseModal"]').first().click();
    await expect(page.locator('#modal')).toBeVisible();

    await page.route('**/api/knowledge-base/bases/product-docs/search', route => route.fulfill({
        status: 200, contentType: 'application/json', body: JSON.stringify([
            { docId: 'd1', score: 0.876, text: '这是检索命中的原文内容。', metadata: { title: '产品手册', chunkIndex: 2 } }
        ])
    }));
    await page.fill('#kbSearchQuery', '产品');
    await page.locator('#kbSearchRunBtn').click();
    await expect(page.locator('#kbSearchResults')).toContainText('产品手册');
    await expect(page.locator('#kbSearchResults')).toContainText('第 3 段');
    await expect(page.locator('#kbSearchResults')).toContainText('88%');
    await expect(page.locator('#kbSearchResults')).toContainText('这是检索命中的原文内容。');
    // 短原文无需“展开”；底部只有一个“关闭”按钮。
    await expect(page.locator('.kb-search-result-expand')).toBeHidden();
    await expect(page.locator('#modalConfirm')).toBeHidden();
    await expect(page.locator('#modalCancel')).toHaveText('关闭');
});

test('新建弹窗被取消后，下一个弹窗的确认按钮不会残留禁用态', async ({ page }) => {
    await openKnowledgeBasePage(page);
    await page.locator('#kbCreateBaseBtn').click();
    await expect(page.locator('#modalConfirm')).toBeDisabled();
    await page.locator('#modalCancel').click();
    await expect(page.locator('#modal')).toBeHidden();

    await page.locator('[data-app-action="showIngestToKnowledgeBaseModal"]').first().click();
    await expect(page.locator('#modalConfirm')).toBeVisible();
    await expect(page.locator('#modalConfirm')).toBeEnabled();
});

test('检索弹窗仅关键词命中（无 metadata.title）时显示"未命名"', async ({ page }) => {
    await openKnowledgeBasePage(page);
    await page.locator('[data-app-action="showSearchKnowledgeBaseModal"]').first().click();

    await page.route('**/api/knowledge-base/bases/product-docs/search', route => route.fulfill({
        status: 200, contentType: 'application/json', body: JSON.stringify([
            { docId: 'd2', score: 0.5, text: 'apple banana', metadata: {} }
        ])
    }));
    await page.fill('#kbSearchQuery', 'apple');
    await page.locator('#kbSearchRunBtn').click();
    await expect(page.locator('#kbSearchResults')).toContainText('未命名');
    await expect(page.locator('#kbSearchResults')).toContainText('apple banana');
});

test('删除知识库弹出确认框，文案说明永久删除对应向量库集合', async ({ page }) => {
    await openKnowledgeBasePage(page);
    await page.locator('[data-app-action="deleteKnowledgeBase"]').first().click();
    await expect(page.locator('#modal')).toContainText('Qdrant 集合');
    await expect(page.locator('#modal')).toContainText('永久删除');
});

test('删除确认文案随当前向量库类型变化，不写死 Qdrant', async ({ page }) => {
    await openKnowledgeBasePage(page, {
        '/api/knowledge-base/store': storePayload({ type: 'acme-vector', url: 'https://acme.example.com', options: { database: 'db1', region: 'cn-hangzhou' } })
    });
    await page.locator('[data-app-action="deleteKnowledgeBase"]').first().click();
    await expect(page.locator('#modal')).toContainText('Acme 向量云 集合');
    await expect(page.locator('#modal')).not.toContainText('Qdrant');
});

// ==================== 向量库通用接入抽象 §4.12：描述符驱动渲染 ====================

test('类型下拉按 group 分组展示 optgroup，不写死候选项', async ({ page }) => {
    await openKnowledgeBasePage(page);
    await expandKnowledgeBaseConfig(page);
    const select = page.locator('#kbStoreType');
    await expect(select.locator('optgroup[label="开源自建"] option')).toHaveCount(1);
    await expect(select.locator('optgroup[label="云托管"] option')).toHaveCount(1);
    await expect(select.locator('option', { hasText: 'Acme 向量云' })).toHaveCount(1);
});

test('页面说明/空态/整页都不出现写死的 Qdrant 字样（当前类型为 Acme 向量云时）', async ({ page }) => {
    await openKnowledgeBasePage(page, {
        '/api/knowledge-base/store': storePayload({
            type: 'acme-vector', url: 'https://acme.example.com', options: { database: 'db1', region: 'cn-hangzhou' }
        }),
        '/api/knowledge-base/bases': []
    });
    await expandKnowledgeBaseConfig(page);
    // 类型下拉本身列出全部已注册类型，"Qdrant" 作为候选项合法存在；
    // 真正不应写死 Qdrant 的是说明文案、空态与配置卡标题区域。
    await expect(page.locator('#kbPageDesc')).not.toContainText('Qdrant');
    await expect(page.locator('#kbBasesList')).not.toContainText('Qdrant');
    await expect(page.locator('#kbBasesList')).toContainText('Acme 向量云');
    await expect(page.locator('.kb-config-card h3').first()).not.toContainText('Qdrant');
});

test('切换到第二个类型后动态渲染其字段：SECRET 显示已保存掩码占位，SELECT 列出 choices', async ({ page }) => {
    // 知识库数量为 0 时切换不弹确认条，直接就地渲染新类型字段。
    await openKnowledgeBasePage(page, { '/api/knowledge-base/bases': [] });
    await expandKnowledgeBaseConfig(page);
    await page.selectOption('#kbStoreType', 'acme-vector');
    await expect(page.locator('#kbStoreSwitchConfirm')).toBeHidden();
    await expect(page.locator('[data-kb-field-key="url"] input')).toBeVisible();
    const secretInput = page.locator('[data-kb-field-key="options.database"] input');
    await expect(secretInput).toHaveAttribute('type', 'password');
    const regionSelect = page.locator('[data-kb-field-key="options.region"] select');
    await expect(regionSelect.locator('option')).toHaveCount(2);
});

test('能力提示行：readAfterWrite=false、maxTopK<100 时显示对应提示', async ({ page }) => {
    await openKnowledgeBasePage(page, {
        '/api/knowledge-base/store': storePayload({ type: 'acme-vector', url: 'https://acme.example.com', options: { database: 'db1', region: 'cn-hangzhou' } })
    });
    await expandKnowledgeBaseConfig(page);
    await expect(page.locator('#kbStoreCapabilityHints')).toContainText('写入后约数秒可检索');
    await expect(page.locator('#kbStoreCapabilityHints')).toContainText('关键词索引仅存本地');
    await expect(page.locator('#kbStoreCapabilityHints')).toContainText('单次最多返回 20 条');
});

test('能力提示行：qdrant 描述符各项能力齐全时不显示任何提示', async ({ page }) => {
    await openKnowledgeBasePage(page);
    await expandKnowledgeBaseConfig(page);
    await expect(page.locator('#kbStoreCapabilityHints')).toBeEmpty();
});

test('知识库非空时切换类型弹出就地确认条，取消后下拉回滚且表单不受影响', async ({ page }) => {
    await openKnowledgeBasePage(page);
    await expandKnowledgeBaseConfig(page);
    await page.selectOption('#kbStoreType', 'acme-vector');
    await expect(page.locator('#kbStoreSwitchConfirm')).toBeVisible();
    await expect(page.locator('#kbStoreSwitchConfirm')).toContainText('3 个知识库将不可见');
    // 确认条必须是卡片内就地展示，不能复用全局 #modal（会抹掉当前表单）。
    await expect(page.locator('#modal')).toBeHidden();

    await page.locator('#kbStoreSwitchCancel').click();
    await expect(page.locator('#kbStoreSwitchConfirm')).toBeHidden();
    await expect(page.locator('#kbStoreType')).toHaveValue('qdrant');
    await expect(page.locator('[data-kb-field-key="url"] input')).toHaveValue('http://127.0.0.1:6333');
});

test('知识库非空时切换类型并确认后，渲染新类型字段', async ({ page }) => {
    await openKnowledgeBasePage(page);
    await expandKnowledgeBaseConfig(page);
    await page.selectOption('#kbStoreType', 'acme-vector');
    await page.locator('#kbStoreSwitchGo').click();
    await expect(page.locator('#kbStoreSwitchConfirm')).toBeHidden();
    await expect(page.locator('[data-kb-field-key="options.region"] select')).toBeVisible();
});

test('A→B 确认后切回已保存的类型 A：url 恢复为已保存值，SECRET 占位恢复"已保存，留空保持不变"', async ({ page }) => {
    // 已保存类型 qdrant 带有已保存的 apiKey，用于验证切回后掩码占位是否恢复。
    await openKnowledgeBasePage(page, {
        '/api/knowledge-base/store': storePayload({ apiKey: 'saved-secret' })
    });
    await expandKnowledgeBaseConfig(page);
    // qdrant（已保存类型）→ acme-vector，知识库非空需确认。
    await page.selectOption('#kbStoreType', 'acme-vector');
    await page.locator('#kbStoreSwitchGo').click();
    await expect(page.locator('#kbStoreSwitchConfirm')).toBeHidden();

    // 切回已保存类型 qdrant：知识库非空，仍会先弹确认条，确认后不是"新类型待填写"，
    // 而是应原样展示已保存配置。
    await page.selectOption('#kbStoreType', 'qdrant');
    await expect(page.locator('#kbStoreSwitchConfirm')).toBeVisible();
    await page.locator('#kbStoreSwitchGo').click();
    await expect(page.locator('#kbStoreSwitchConfirm')).toBeHidden();
    await expect(page.locator('[data-kb-field-key="url"] input')).toHaveValue('http://127.0.0.1:6333');
    await expect(page.locator('[data-kb-field-key="apiKey"] input')).toHaveAttribute('placeholder', '已保存，留空保持不变');
});

test('保存时请求体按 options.* 拆分字段，未改动的已保存密钥不会被覆盖提交', async ({ page }) => {
    await openKnowledgeBasePage(page, {
        '/api/knowledge-base/store': storePayload({ type: 'acme-vector', url: 'https://acme.example.com', options: { database: 'db1', region: 'us-west' } })
    });
    await expandKnowledgeBaseConfig(page);
    let capturedBody = null;
    await page.route('**/api/knowledge-base/store', route => {
        if (route.request().method() === 'PUT') {
            capturedBody = route.request().postDataJSON();
            return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, message: '已保存', switched: false, usable: true, visibleKbCount: 2 }) });
        }
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(storePayload({ type: 'acme-vector', url: 'https://acme.example.com', options: { database: 'db1', region: 'us-west' } })) });
    });
    await page.locator('#kbStoreSaveBtn').click();
    await expect.poll(() => capturedBody).not.toBeNull();
    expect(capturedBody.type).toBe('acme-vector');
    expect(capturedBody.url).toBe('https://acme.example.com');
    expect(capturedBody.options.region).toBe('us-west');
    // SECRET 字段留空（未改动）不应出现在提交体里。
    expect(capturedBody.options.database).toBeUndefined();
});

test('测试连接发送当前表单草稿，无需先保存', async ({ page }) => {
    await openKnowledgeBasePage(page);
    await expandKnowledgeBaseConfig(page);
    await page.fill('[data-kb-field-key="url"] input', 'http://10.0.0.9:6333');
    let capturedBody = null;
    await page.route('**/api/knowledge-base/store/test', route => {
        capturedBody = route.request().postDataJSON();
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, elapsedMs: 12 }) });
    });
    await page.locator('#kbStoreTestBtn').click();
    await expect.poll(() => capturedBody).not.toBeNull();
    expect(capturedBody.url).toBe('http://10.0.0.9:6333');
    expect(capturedBody.type).toBe('qdrant');
    await expect(page.locator('#kbStoreTestResult')).toContainText('连接成功');
});

// ==================== 从向量库导入已有知识库 §4.12 ====================

test('discover=true 且知识库为空时，空态显示"从向量库导入已有知识库"按钮', async ({ page }) => {
    await openKnowledgeBasePage(page, { '/api/knowledge-base/bases': [] });
    await expect(page.locator('#kbBasesList')).toContainText('还没有知识库');
    await expect(page.locator('.data-state-action')).toHaveText('从向量库导入已有知识库');
});

test('discover=false 时，空态不显示导入按钮', async ({ page }) => {
    await openKnowledgeBasePage(page, {
        '/api/knowledge-base/store': storePayload({ type: 'acme-vector', url: 'https://acme.example.com', options: { database: 'db1', region: 'cn-hangzhou' } }),
        '/api/knowledge-base/bases': []
    });
    await expect(page.locator('#kbBasesList')).toContainText('还没有知识库');
    await expect(page.locator('.data-state-action')).toHaveCount(0);
});

test('导入流程：扫描列出候选集合，填写知识库名后点击导入，调用 adopt 并刷新列表', async ({ page }) => {
    await openKnowledgeBasePage(page, { '/api/knowledge-base/bases': [] });

    await page.route('**/api/knowledge-base/store/discover', route => route.fulfill({
        status: 200, contentType: 'application/json', body: JSON.stringify([
            { physicalName: 'glados_legacy_docs', suggestedKbId: 'legacy-docs', dimension: 1536, hasSentinel: true }
        ])
    }));
    await page.locator('.data-state-action').click();
    await expect(page.locator('.kb-discover-row')).toContainText('glados_legacy_docs');
    await expect(page.locator('.kb-discover-row')).toContainText('1536 维');
    await expect(page.locator('.kb-discover-kbid-input')).toHaveValue('legacy-docs');

    let adoptBody = null;
    await page.route('**/api/knowledge-base/bases/adopt', route => {
        adoptBody = route.request().postDataJSON();
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, message: '已导入', kbId: 'legacy-docs' }) });
    });
    await page.route('**/api/knowledge-base/bases', route => route.fulfill({
        status: 200, contentType: 'application/json', body: JSON.stringify(basesPayload())
    }));
    await page.locator('[data-app-action="adoptKnowledgeBaseDiscoverCandidate"]').click();
    await expect.poll(() => adoptBody).not.toBeNull();
    expect(adoptBody.physicalName).toBe('glados_legacy_docs');
    expect(adoptBody.kbId).toBe('legacy-docs');
    await expect(page.locator('.toast')).toContainText('已导入');
    await expect(page.locator('#kbBasesList')).toContainText('128 个分段');
});

test('导入流程：没有可导入集合时提示"没有可导入的集合"', async ({ page }) => {
    await openKnowledgeBasePage(page, { '/api/knowledge-base/bases': [] });
    await page.route('**/api/knowledge-base/store/discover', route => route.fulfill({
        status: 200, contentType: 'application/json', body: JSON.stringify([])
    }));
    await page.locator('.data-state-action').click();
    await expect(page.locator('#kbDiscoverImport')).toContainText('没有可导入的集合');
});

test('TEXT/URL 字段无已保存值时回退展示 field.defaultValue', async ({ page }) => {
    // collectionPrefix（TEXT，defaultValue: 'glados_'）未保存值时，应回退展示默认值而非空白。
    await openKnowledgeBasePage(page, {
        '/api/knowledge-base/store': storePayload({ collectionPrefix: '' })
    });
    await expandKnowledgeBaseConfig(page);
    await expect(page.locator('[data-kb-field-key="collectionPrefix"] input')).toHaveValue('glados_');
});

test('导入候选 dimension=0 表示未知（后端约定），显示"维度未知"而不是"0 维"', async ({ page }) => {
    await openKnowledgeBasePage(page, { '/api/knowledge-base/bases': [] });
    await page.route('**/api/knowledge-base/store/discover', route => route.fulfill({
        status: 200, contentType: 'application/json', body: JSON.stringify([
            { physicalName: 'glados_unknown_dim', suggestedKbId: 'unknown-dim', dimension: 0, hasSentinel: true }
        ])
    }));
    await page.locator('.data-state-action').click();
    await expect(page.locator('.kb-discover-row')).toContainText('维度未知');
    await expect(page.locator('.kb-discover-row')).not.toContainText('0 维');
});

// ==================== 布局：无横向溢出 §6.6.8 ====================

const LAYOUT_VIEWPORTS = [
    { width: 900, height: 900 },
    { width: 1440, height: 900 }
];

for (const viewport of LAYOUT_VIEWPORTS) {
    for (const theme of ['light', 'dark']) {
        test(`知识库页面在 ${viewport.width}px ${theme} 主题下无横向溢出`, async ({ page }) => {
            await page.setViewportSize(viewport);
            await openKnowledgeBasePage(page, {}, { version: 2, colorScheme: theme, minimalAppearance: false });

            const overflow = await page.evaluate(() =>
                document.documentElement.scrollWidth - document.documentElement.clientWidth);
            expect(overflow).toBeLessThanOrEqual(1);
        });
    }
}

test('1440x900 视口下两张配置卡的保存/测试按钮完整可见', async ({ page }) => {
    await page.setViewportSize({ width: 1440, height: 900 });
    await openKnowledgeBasePage(page);
    await expandKnowledgeBaseConfig(page);

    for (const id of ['kbStoreTestBtn', 'kbStoreSaveBtn', 'kbEmbeddingTestBtn', 'kbEmbeddingSaveBtn']) {
        const locator = page.locator('#' + id);
        await expect(locator).toBeVisible();
        const box = await locator.boundingBox();
        expect(box).not.toBeNull();
        expect(box.width).toBeGreaterThan(0);
        expect(box.height).toBeGreaterThan(0);
    }
});

// ==================== 连接配置折叠 §6.6.7 ====================

test('已配置完成时连接配置默认折叠，首屏直接露出知识库列表', async ({ page }) => {
    await openKnowledgeBasePage(page);
    await expect(page.locator('#kbConfigToggle')).toHaveAttribute('aria-expanded', 'false');
    await expect(page.locator('#kbConfigPanel')).toBeHidden();
    await expect(page.locator('#kbConfigSummary')).toContainText('Qdrant');
    await expect(page.locator('#kbConfigSummary')).toContainText('text-embedding-3-small');
    // 折叠的意义是把列表提到首屏：列表顶部不应被推到视口之外。
    const list = await page.locator('#kbBasesList').boundingBox();
    const viewport = page.viewportSize();
    expect(list).not.toBeNull();
    expect(list.y).toBeLessThan(viewport.height);
});

test('语义检索是可选能力：任一项未配置时连接配置仍默认折叠', async ({ page }) => {
    await openKnowledgeBasePage(page, {
        '/api/knowledge-base/status': statusPayload({
            embeddingConfigured: false, vectorReady: false, localBaseCount: 3
        }),
        '/api/knowledge-base/embedding': embeddingPayload({ configured: false, baseUrl: '', model: '' })
    });
    // 首屏应该让给知识库列表，而不是一进来就摊开空白的向量库配置卡。
    await expect(page.locator('#kbConfigToggle')).toHaveAttribute('aria-expanded', 'false');
    await expect(page.locator('#kbConfigPanel')).toBeHidden();
    await expect(page.locator('#kbConfigSummary')).toContainText('向量化模型未配置');
    await expect(page.locator('#kbCreateBaseBtn')).not.toBeDisabled();
});

test('手动展开/收起会被记住，下次进入页面沿用用户选择', async ({ page }) => {
    await openKnowledgeBasePage(page);
    await page.locator('#kbConfigToggle').click();
    await expect(page.locator('#kbConfigPanel')).toBeVisible();
    expect(await page.evaluate(() => localStorage.getItem('glados_kb_config_collapsed'))).toBe('0');

    await page.reload();
    await expect.poll(() => page.evaluate(() =>
        Boolean(window.app && typeof window.app.loadKnowledgeBasePage === 'function')),
        { timeout: 10_000 }).toBe(true);
    await expect(page.locator('#kbConfigToggle')).toHaveAttribute('aria-expanded', 'true');
    await expect(page.locator('#kbConfigPanel')).toBeVisible();
});

test('保存成功后两项都齐备时连接配置自动收起', async ({ page }) => {
    await openKnowledgeBasePage(page);
    await page.locator('#kbConfigToggle').click();
    await expect(page.locator('#kbConfigPanel')).toBeVisible();
    await page.route('**/api/knowledge-base/store', route => {
        if (route.request().method() === 'PUT') {
            return route.fulfill({
                status: 200, contentType: 'application/json',
                body: JSON.stringify({ success: true, message: '已保存', switched: false, usable: true, visibleKbCount: 2 })
            });
        }
        return route.fulfill({
            status: 200, contentType: 'application/json',
            body: JSON.stringify(storePayload())
        });
    });
    await page.locator('#kbStoreSaveBtn').click();
    await expect(page.locator('#kbConfigPanel')).toBeHidden();
    await expect(page.locator('#kbConfigToggle')).toHaveAttribute('aria-expanded', 'false');
});
