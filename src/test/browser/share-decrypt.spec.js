const { test, expect } = require('@playwright/test');
const fs = require('fs');
const path = require('path');
const { pathToFileURL } = require('url');

/**
 * 配置加密分享 - 离线解密器（设计 §8 / §12.2）
 *
 * 用 Java 侧生成的固定向量（src/test/resources/share/vectors.json）在 file:// 下
 * 打开 share-decrypt.html 解密，断言明文逐字节一致。这类测试能发现 AAD 换行、
 * base64 变体、UTF-8 编码等"两边各自看都对"的问题。
 */

const VECTORS_PATH = path.resolve(__dirname, '../resources/share/vectors.json');
const PAGE_PATH = path.resolve(__dirname, '../../main/resources/web/share-decrypt.html');

function loadVectors() {
    return JSON.parse(fs.readFileSync(VECTORS_PATH, 'utf8')).vectors;
}

test.beforeAll(() => {
    expect(fs.existsSync(PAGE_PATH), 'share-decrypt.html 必须随 web 资源一起发布').toBeTruthy();
});

async function openPage(browser) {
    const page = await browser.newPage();
    // file:// 页面不应该发起任何请求；出现网络请求即判失败（设计 §8.2 约束 4）
    const requests = [];
    page.on('request', request => {
        if (!request.url().startsWith('file:')) requests.push(request.url());
    });
    await page.goto(pathToFileURL(PAGE_PATH).href);
    return { page, requests };
}

/**
 * 解密一次并等到本轮真正结束（按钮从「解密中…」恢复），
 * 否则随后的 fill/click 会落到仍在解密中的页面上。
 */
async function decrypt(page, shareText, password) {
    await page.fill('#shareText', shareText);
    await page.fill('#password', password);
    await page.click('#decryptBtn');
    await expect(page.locator('#decryptBtn')).toHaveText('解密并预览');
}

async function webCryptoSkipped(page) {
    const supported = await page.evaluate(() => Boolean(window.crypto && window.crypto.subtle));
    test.skip(!supported, '当前浏览器 file:// 下不提供 WebCrypto；页面会显示 CLI 回退指引');
}

test('WebCrypto 在 file:// 下可用（Safari 需实测）', async ({ browser }) => {
    const { page } = await openPage(browser);
    const supported = await page.evaluate(() => Boolean(window.crypto && window.crypto.subtle));
    // 记录探测结果，方便在 Safari 上定位"页面不可用"的原因
    console.log(`[share-decrypt] crypto.subtle on file:// = ${supported}`);
    test.skip(!supported, '当前浏览器 file:// 下不提供 WebCrypto；页面会显示 CLI 回退指引');
    await expect(page.locator('#supportBox')).toBeHidden();
    await page.close();
});

test('Java 生成的向量能在离线页面解出同一明文', async ({ browser }) => {
    const vectors = loadVectors();
    expect(vectors.length).toBeGreaterThanOrEqual(2);

    const { page, requests } = await openPage(browser);
    await webCryptoSkipped(page);

    // 逐个向量解密；摘要必须反映信封里的真实内容，且失败不串味
    for (const vector of vectors) {
        await decrypt(page, JSON.stringify(vector.envelope), vector.password);
        await expect(page.locator('#resultCard')).toBeVisible();
        await expect(page.locator('#errorBox')).toBeHidden();
        await expect(page.locator('#summaryMeta')).toContainText('包含密钥');
    }

    // 导出明文必须输入 EXPORT；导出内容与 Java 明文逐字节一致
    const vector = vectors[0];
    await decrypt(page, JSON.stringify(vector.envelope), vector.password);
    await expect(page.locator('#resultCard')).toBeVisible();

    await page.fill('#exportConfirm', 'WRONG');
    await page.click('#exportBtn');
    await expect(page.locator('#errorBox')).toContainText('EXPORT');

    await page.fill('#exportConfirm', 'EXPORT');
    // file:// 下 Chromium 不放行真实下载事件；截获下载链接的 data: URI，
    // 走的是与下载完全相同的导出路径。
    await page.evaluate(() => {
        window.__shareExportData = null;
        var originalClick = HTMLAnchorElement.prototype.click;
        HTMLAnchorElement.prototype.click = function () {
            if (this.download && this.href.indexOf('data:') === 0) {
                var payload = this.href.substring(this.href.indexOf(',') + 1);
                window.__shareExportData = decodeURIComponent(payload);
                return;
            }
            return originalClick.call(this);
        };
    });
    await page.click('#exportBtn');
    // 页面 CSP 不含 'unsafe-eval'，waitForFunction 的轮询会被阻断；用 evaluate 轮询。
    let exported = null;
    for (let attempt = 0; attempt < 50 && exported === null; attempt++) {
        exported = await page.evaluate(() => window.__shareExportData);
        if (exported === null) await page.waitForTimeout(100);
    }
    expect(exported).toBe(vector.plaintext);

    expect(requests, '离线页面不得发起任何网络请求').toEqual([]);
    await page.close();
});

test('错误口令与篡改给出固定文案，且不展示内容', async ({ browser }) => {
    const vector = loadVectors()[0];
    const { page } = await openPage(browser);
    await webCryptoSkipped(page);

    await decrypt(page, JSON.stringify(vector.envelope), 'definitely-not-the-password');
    await expect(page.locator('#errorBox')).toHaveText('口令错误，或文件已损坏/被篡改。');
    await expect(page.locator('#resultCard')).toBeHidden();

    // 单字节篡改 ciphertext
    const tampered = JSON.parse(JSON.stringify(vector.envelope));
    const ciphertext = tampered.payload.ciphertext;
    tampered.payload.ciphertext = (ciphertext[0] === 'A' ? 'B' : 'A') + ciphertext.slice(1);
    await decrypt(page, JSON.stringify(tampered), vector.password);
    await expect(page.locator('#errorBox')).toHaveText('口令错误，或文件已损坏/被篡改。');
    await expect(page.locator('#resultCard')).toBeHidden();

    // 未知版本单独提示，但仍不展示内容
    const future = JSON.parse(JSON.stringify(vector.envelope));
    future.format = 2;
    await decrypt(page, JSON.stringify(future), vector.password);
    await expect(page.locator('#errorBox')).toContainText('不支持的文件版本');
    await expect(page.locator('#resultCard')).toBeHidden();
    await page.close();
});

test('分组展示的口令原样粘贴也能解密', async ({ browser }) => {
    // 取一个不含连字符的向量：分组后是否仍能解开才有意义
    const vector = loadVectors().find(v => !v.password.includes('-')) || loadVectors()[1];
    const { page } = await openPage(browser);
    await webCryptoSkipped(page);

    // 与 ShareCipher.formatPassword 一致：每 5 位插入一个连字符
    const grouped = vector.password.split('').map((c, i) =>
        (i > 0 && i % 5 === 0 ? '-' : '') + c).join('');
    await decrypt(page, JSON.stringify(vector.envelope), grouped);
    await expect(page.locator('#resultCard')).toBeVisible();
    await page.close();
});

test('密钥默认脱敏，点显示才展开', async ({ browser }) => {
    const vector = loadVectors()[0];
    const { page } = await openPage(browser);
    await webCryptoSkipped(page);

    await decrypt(page, JSON.stringify(vector.envelope), vector.password);
    await expect(page.locator('#resultCard')).toBeVisible();

    const masked = page.locator('#providersView .hidden-key').first();
    await expect(masked).toBeVisible();
    await expect(masked).toContainText('****');
    await expect(page.locator('#providersView code[hidden]').first()).toBeHidden();

    await page.locator('#providersView button', { hasText: '显示' }).first().click();
    await expect(page.locator('#providersView code').first()).toBeVisible();
    await expect(page.locator('#providersView code').first()).toHaveText('sk-test-123');
    await page.close();
});
