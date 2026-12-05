import { chromium } from 'playwright';
const browser = await chromium.launch();
const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
const errs = [];
page.on('pageerror', e => errs.push(e.message));
await page.goto('http://localhost:5173/', { waitUntil: 'networkidle' });
await page.evaluate(() => {
  localStorage.setItem('glados-pet.ai.config.v1', JSON.stringify({
    baseUrl: 'http://localhost:8899/v1', path: '/chat/completion/v1', apiKey: 'sk-mock',
    model: 'gpt-4o-mini', temperature: 0.2, maxTokens: 16384, timeoutMs: 180000,
    vision: true, jsonMode: false, maxHistoryTurns: 8, contextBudgetTokens: 32000,
    autoRepairRounds: 1, posePolicy: 'full', thinkingMode: 'off',
    incrementalDelivery: true, deliveryMode: 'per-state',
    imageGen: { enabled: true, baseUrl: 'http://localhost:8899/v1', path: '/images/generations',
      apiKey: 'sk-mock', model: 'mock-image-1', size: '1024x1024', quality: 'high', style: '',
      poses: true, keepCharacterConsistency: true, background: 'transparent', timeoutMs: 180000, extraHeaders: {} },
    persistKey: false, extraHeaders: {},
  }));
});
await page.reload({ waitUntil: 'networkidle' });
await page.waitForTimeout(800);
await page.keyboard.press('Control+k');
await page.waitForTimeout(500);
await page.getByRole('button', { name: '一键交付', exact: true }).click();
await page.waitForTimeout(400);
await page.getByLabel('交付目标').fill('一个蓝裙短发的少女，像素风格');
await page.getByRole('button', { name: '开始一键交付', exact: true }).click();

for (let i = 0; i < 40; i++) {
  await page.waitForTimeout(2000);
  const t = await page.locator('.ai-float').innerText();
  if (/操作清单|交付失败/.test(t)) break;
}

// 勾全选 + 批准 + 应用
await page.getByRole('button', { name: '全选', exact: true }).click().catch(()=>{});
await page.waitForTimeout(400);
await page.getByRole('button', { name: '批准高风险项', exact: true }).click().catch(()=>{});
await page.waitForTimeout(400);
const btns = await page.locator('.ai-float button').allInnerTexts();
console.log('审阅按钮:', btns.map(b=>b.trim()).filter(Boolean).slice(-8).join(' | '));
// 逐张交付模式下骨架与姿态已自动落进工程，这里只读取结果，不重复应用。
const panel = await page.locator('.ai-float').innerText();
const line = panel.split('\n').map(x=>x.trim()).filter(Boolean).find(x => x.includes('逐张交付'));
console.log('逐张交付说明:', line || '(无)');
await page.screenshot({ path: '/tmp/after-apply.png' });
const tree = await page.locator('.tree').innerText();
console.log('工程结构:', tree.slice(0, 160).replace(/\n/g,' / '));
console.log('错误:', errs.length, errs.slice(0,2).join(' | '));
await browser.close();
