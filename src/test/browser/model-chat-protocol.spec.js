const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

const model = { name: 'responses-model', provider: 'openai', model: 'gpt-test', type: 'text',
    authorized: true, chatProtocol: 'RESPONSES', unsupportedParams: ['temperature'], maxContextSize: 128000 };
async function boot(page) {
    await installApiFixtures(page, {
        '/api/models': [model], '/api/config/model': { provider: 'openai', model: model.name },
        '/api/providers': [{ name: 'openai', authorized: true, apiBase: 'https://api.openai.com/v1' }]
    });
    await page.addInitScript(() => localStorage.setItem('glados_embedded_guide_v1', JSON.stringify({ owner: { hasChoice: true, dismissed: true, started: false } })));
    await page.goto('/');
    await page.evaluate(() => { window.location.hash = '#model-management'; });
    await expect(page.locator('#modelsMgmtTableBody')).toBeVisible();
}
test('编辑模型回显聊天协议，修改后发送独立的协议和屏蔽参数字段', async ({ page }) => {
    await boot(page);
    const writes = [];
    await page.route(/\/api\/models(\/|\?|$)/, async route => {
        if (route.request().method() === 'PUT') writes.push(route.request().postDataJSON());
        return route.fallback();
    });
    await page.evaluate(() => window.app.editModel('responses-model'));
    await expect(page.locator('#modalEditChatProtocol')).toHaveValue('RESPONSES');
    await expect(page.locator('#modalEditUnsupportedParams')).toHaveValue('temperature');
    await page.locator('#modalEditChatProtocol').selectOption('CHAT_COMPLETIONS');
    await page.locator('#modalEditUnsupportedParams').fill('temperature, reasoning_effort');
    await page.locator('#modalConfirm').click();
    await expect(page.locator('#modal')).not.toHaveClass(/active/);
    expect(writes).toHaveLength(1);
    expect(writes[0].chatProtocol).toBe('CHAT_COMPLETIONS');
    expect(writes[0].unsupportedParams).toEqual(['temperature', 'reasoning_effort']);
});
test('复制保留协议；新模型保持 Chat Completions 默认值', async ({ page }) => {
    await boot(page);
    await page.evaluate(() => window.app.copyModel('responses-model'));
    await expect(page.locator('#modalChatProtocol')).toHaveValue('RESPONSES');
    await expect(page.locator('#modalUnsupportedParams')).toHaveValue('temperature');
    await page.locator('#modalCancel').click();
    await page.locator('#addModelMgmtBtn').click();
    await expect(page.locator('#modalChatProtocol')).toHaveValue('CHAT_COMPLETIONS');
    await expect(page.locator('#modalUnsupportedParams')).toHaveValue('');
});

test('上游存储默认关闭，开启上下文串联需要显式勾选', async ({ page }) => {
    await boot(page);
    const writes = [];
    await page.route(/\/api\/models(\/|\?|$)/, async route => {
        if (route.request().method() === 'PUT') writes.push(route.request().postDataJSON());
        return route.fallback();
    });
    await page.evaluate(() => window.app.editModel('responses-model'));
    await expect(page.locator('#modalEditResponsesStateful')).not.toBeChecked();
    await expect(page.locator('#modalBody')).toContainText('store=true');
    await page.locator('#modalEditResponsesStateful').check();
    await page.locator('#modalConfirm').click();
    await expect(page.locator('#modal')).not.toHaveClass(/active/);
    expect(writes).toHaveLength(1);
    expect(writes[0].responsesStateful).toBe(true);
});
