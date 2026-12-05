import { chromium } from 'playwright';
const browser = await chromium.launch();
const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
const errors = [];
page.on('pageerror', (e) => errors.push(e.message));

await page.goto('http://localhost:5173/', { waitUntil: 'networkidle' });
await page.evaluate(() => {
  const cfg = {
    baseUrl: 'http://localhost:8899/v1', path: '/chat/completion/v1', apiKey: 'sk-mock',
    model: 'gpt-4o-mini', temperature: 0.2, maxTokens: 16384, timeoutMs: 180000,
    vision: true, jsonMode: false, maxHistoryTurns: 8, contextBudgetTokens: 32000,
    autoRepairRounds: 1, posePolicy: 'full', thinkingMode: 'off',
    incrementalDelivery: true, deliveryMode: 'per-state',
    imageGen: {
      enabled: true, baseUrl: 'http://localhost:8899/v1', path: '/images/generations',
      apiKey: 'sk-mock', model: 'mock-image-1', size: '1024x1024', quality: 'high', style: '',
      poses: true, keepCharacterConsistency: true, background: 'transparent',
      timeoutMs: 180000, extraHeaders: {},
    },
    persistKey: false, extraHeaders: {},
  };
  localStorage.setItem('glados-pet.ai.config.v1', JSON.stringify(cfg));
});
await page.reload({ waitUntil: 'networkidle' });
await page.waitForTimeout(1000);

await page.keyboard.press('Control+k');
await page.waitForTimeout(500);
await page.getByRole('button', { name: '一键交付', exact: true }).click();
await page.waitForTimeout(600);

await page.getByLabel('交付目标').fill('一个蓝裙短发的少女，像素风格（transparent background）');
await page.waitForTimeout(300);
const btns = await page.locator('.ai-float button').allInnerTexts();
console.log('按钮:', btns.map(b=>b.trim()).filter(Boolean).join(' | '));

// 点「一键交付」的启动按钮
await page.getByRole('button', { name: '开始一键交付', exact: true }).click();
console.log('已点击「开始一键交付」');

for (let i = 0; i < 40; i++) {
  await page.waitForTimeout(2000);
  const t = await page.locator('.ai-float').innerText();
  if (/交付完成|交付失败|已取消|等待确认|方案已就绪/.test(t)) break;
}

const panel = await page.locator('.ai-float').innerText();
console.log('--- 面板 ---');
console.log(panel.split('\n').map(l=>l.trim()).filter(Boolean).slice(0,30).join('\n'));
console.log('--- 错误 ---', errors.length, errors.slice(0,3).join(' | '));
await page.screenshot({ path: '/tmp/e2e-result.png' });
await browser.close();
