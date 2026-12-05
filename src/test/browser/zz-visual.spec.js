const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');
// 正式几何回归（V-10 口径统一）：审批卡片必须留在安全面板容器内。
// 不再标 [diagnostic]——playwright.config.js 的 grepInvert 会把带该标记的
// 手动诊断用例排除出门禁。
test('安全配置：审批卡片保持在内容容器内', async ({ page }, testInfo) => {
  await page.setViewportSize({ width: 1440, height: 1000 });
  await page.addInitScript(() => {
    localStorage.setItem('glados_appearance', JSON.stringify({ version: 2, colorScheme: 'light', minimalAppearance: false }));
  });
  await installApiFixtures(page, {
    '/api/config/agent': {
      workspace: '/tmp/w',
      security: { approvalMode: 'AUTO', fileAccess: 'HOST_ACCESSIBLE', approvalPolicyVersion: 3,
        commandRules: [{ id:'r1', name:'系统提权需审批', enabled:true, matchType:'EXECUTABLE', pattern:'sudo', description:'系统权限变更前审查', revision:1 }],
        auditAi: { enabled: true, model: 'gpt-4o' } },
      configRevision: 7,
      metadata: [
        { id: 'security.approvalMode', key: 'approvalMode', meaning: '决定一个操作如何被授权：手动逐项确认、自动在当前范围内批准、全自动直接放行', effect: '目录范围变化不会改变审批规则', risk: '可能改变访问或审批范围；仍受身份权限和硬隔离约束' },
        { id: 'security.fileAccess', key: 'fileAccess', meaning: '只决定可访问哪些目录，不改变审批严格程度', effect: '仅工作空间时目录外路径可申请单次例外；允许外部访问只放宽 where，读写仍需按模式授权', risk: '可能改变访问或审批范围；仍受身份权限和硬隔离约束' }
      ]
    }
  });
  await page.goto('/');
  await page.evaluate(() => { window.location.hash = '#environments'; });
  await page.locator('#environment-tab-security').click();
  await expect(page.locator('#environment-panel-security')).toBeVisible();
  const panel = page.locator('#environment-panel-security');
  await expect(panel.locator('.approval-preset-card')).toHaveCount(5);
  const geometry = await panel.evaluate(element => {
    const container = element.getBoundingClientRect();
    const cards = Array.from(element.querySelectorAll('.approval-preset-card'));
    return {
      container: { left: container.left, right: container.right },
      cards: cards.map(card => {
        const box = card.getBoundingClientRect();
        return { left: box.left, right: box.right, width: box.width, height: box.height };
      })
    };
  });
  expect(geometry.cards, '审批模式与目录范围卡片应完成布局').toHaveLength(5);
  for (const [index, card] of geometry.cards.entries()) {
    expect(card.width, `卡片 ${index + 1} 宽度`).toBeGreaterThan(0);
    expect(card.height, `卡片 ${index + 1} 高度`).toBeGreaterThan(0);
    expect(card.left, `卡片 ${index + 1} 左边界`).toBeGreaterThanOrEqual(geometry.container.left - 1);
    expect(card.right, `卡片 ${index + 1} 右边界`).toBeLessThanOrEqual(geometry.container.right + 1);
  }
  await panel.screenshot({ path: testInfo.outputPath('security-panel.png') });
});
