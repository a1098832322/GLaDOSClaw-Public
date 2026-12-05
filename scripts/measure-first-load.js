#!/usr/bin/env node
/**
 * FR-UI-R03 首屏资源预算测量（对生产构建产物实测）。
 *
 * 用法：先 `mvn package -DskipTests`（会执行 esbuild 构建），再
 *   node scripts/measure-first-load.js
 *
 * 测量口径（与验收标准一致）：
 * - 禁用缓存（CDP Network.setCacheDisabled），统计“对话页”首屏
 *   JS/CSS 的请求数与传输字节数（transferSize）
 * - 依次访问各页面，验证按需模块首次进入才加载
 * - 输出 JSON 供报告引用
 */
'use strict';

const http = require('http');
const fs = require('fs');
const path = require('path');
const { chromium } = require('@playwright/test');

const DIST = path.resolve(__dirname, '..', 'target', 'classes', 'web');
const PORT = Number(process.env.GLADOS_MEASURE_PORT || 4180);
const MIME = {
    '.html': 'text/html; charset=utf-8',
    '.js': 'text/javascript; charset=utf-8',
    '.css': 'text/css; charset=utf-8',
    '.json': 'application/json; charset=utf-8',
    '.png': 'image/png',
    '.webp': 'image/webp',
    '.svg': 'image/svg+xml'
};

function startServer() {
    const server = http.createServer((request, response) => {
        const urlPath = decodeURIComponent(new URL(request.url, 'http://127.0.0.1').pathname);
        const relative = urlPath === '/' ? 'index.html' : urlPath.replace(/^\/+/, '');
        const file = path.join(DIST, relative);
        if (!file.startsWith(DIST) || !fs.existsSync(file) || fs.statSync(file).isDirectory()) {
            response.writeHead(404).end('not found');
            return;
        }
        response.writeHead(200, {
            'Content-Type': MIME[path.extname(file)] || 'application/octet-stream',
            'Cache-Control': 'no-cache'
        });
        fs.createReadStream(file).pipe(response);
    });
    return new Promise(resolve => server.listen(PORT, '127.0.0.1', () => resolve(server)));
}

async function main() {
    if (!fs.existsSync(DIST)) {
        console.error('[measure] dist not found: ' + DIST + '（先执行 mvn package -DskipTests）');
        process.exit(1);
    }
    const server = await startServer();
    const browser = await chromium.launch();
    const context = await browser.newContext();
    const page = await context.newPage();
    const session = await context.newCDPSession(page);
    await session.send('Network.setCacheDisabled', { cacheDisabled: true });

    const requests = [];
    page.on('response', async response => {
        const type = response.request().resourceType();
        if (type !== 'script' && type !== 'stylesheet') return;
        let transferSize = 0;
        try {
            const sizes = await response.request().sizes();
            transferSize = (sizes.responseBodySize || 0) + (sizes.responseHeadersSize || 0);
        } catch (error) {
            transferSize = 0;
        }
        requests.push({ url: response.url().split('/').pop(), type, transferSize });
    });

    await page.route('**/api/**', route => route.fulfill({
        status: 200, contentType: 'application/json', body: '{}'
    }));
    await page.goto(`http://127.0.0.1:${PORT}/index.html`, { waitUntil: 'load' });
    await page.waitForTimeout(1200);

    const sum = list => list.reduce((total, item) => total + item.transferSize, 0);
    const js = requests.filter(item => item.type === 'script');
    const css = requests.filter(item => item.type === 'stylesheet');
    const chatPage = {
        jsRequests: js.length,
        cssRequests: css.length,
        jsTransferBytes: sum(js),
        cssTransferBytes: sum(css),
        jsFiles: js.map(item => item.url)
    };

    // 按需加载验证：进入“定时任务”页后应新增 cron 模块请求
    const beforeVisit = requests.length;
    await page.goto(`http://127.0.0.1:${PORT}/index.html#cron`, { waitUntil: 'load' });
    await page.waitForTimeout(1500);
    const cronLoaded = requests.slice(beforeVisit).some(item => item.url.includes('app-cron'));

    const result = {
        measuredAt: new Date().toISOString(),
        dist: path.basename(DIST),
        chatPage,
        lazyLoad: { cronModuleLoadedOnVisit: cronLoaded },
        budget: {
            jsTargetBytes: 800 * 1024,
            jsWithinBudget: chatPage.jsTransferBytes <= 800 * 1024,
            jsRequestsTarget: 12,
            cssRequestsTarget: 8
        }
    };
    console.log(JSON.stringify(result, null, 2));

    await browser.close();
    server.close();
}

main().catch(error => {
    console.error(error);
    process.exit(1);
});
