#!/usr/bin/env node
/**
 * 交互性能基线：长对话、长工具输出、持续流式输出下的三主题对照（06 文档 §10）。
 *
 * 用法：
 *   node scripts/measure-interaction-baseline.js            # 用生产构建产物
 *   GLADOS_WEB_ROOT=src/main/resources/web node scripts/measure-interaction-baseline.js
 *
 * 测量口径与限制（与文档一致，不夸大结论）：
 * - 同一构建、同一数据集、同一视口，交错主题顺序、多轮采集，报告中位数与离散度；
 * - 指标为主线程长任务时长（TaskDuration）与输入反馈耗时，不是 INP / 整机 CPU / 真人每键延迟；
 * - 结果受缓存、GC 与后台轮询影响，只能用于同条件前后对照，不能当作绝对性能成绩。
 */
'use strict';

const http = require('http');
const fs = require('fs');
const path = require('path');
const { chromium } = require('@playwright/test');

const ROOT = path.resolve(__dirname, '..');
const WEB_ROOT = path.resolve(ROOT, process.env.GLADOS_WEB_ROOT || path.join('target', 'classes', 'web'));
const PORT = Number(process.env.GLADOS_INTERACTION_PORT || 4181);
const ROUNDS = Number(process.env.GLADOS_INTERACTION_ROUNDS || 3);
const TURNS = Number(process.env.GLADOS_INTERACTION_TURNS || 100);
const VIEWPORT = { width: 1440, height: 900 };
const THEMES = ['light', 'dark', 'minimal'];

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
        const file = path.join(WEB_ROOT, relative);
        if (!file.startsWith(WEB_ROOT) || !fs.existsSync(file) || fs.statSync(file).isDirectory()) {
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

/**
 * 长对话数据：100 轮问答，每轮附一段工具调用输出。
 * 消息形状与后端 /api/sessions/{id} 返回一致（role/content/时间戳/toolCallRecords），
 * 直接交给 app.loadChatHistory 走应用自己的渲染路径，避免测试侧另写一套渲染。
 */
function buildConversation(turns) {
    const messages = [];
    const base = Date.now() - turns * 60_000;
    for (let index = 0; index < turns; index += 1) {
        const at = base + index * 60_000;
        messages.push({
            role: 'user',
            content: `第 ${index + 1} 轮：请说明这段配置的作用与影响范围。`,
            timestamp: at
        });
        messages.push({
            role: 'assistant',
            content: '这是一段用于性能基线的回答文本。'.repeat(12)
                + '\n\n```json\n' + JSON.stringify({ turn: index + 1, tool: 'read_file', status: 'ok', bytes: 4096 }) + '\n```',
            timestamp: at + 1000,
            toolCallRecords: [{
                toolName: 'read_file',
                status: 'success',
                resultSummary: '读取到的文件内容片段。'.repeat(20),
                arguments: { path: '/app/working/SOUL.md' }
            }]
        });
    }
    return messages;
}

async function installFixtures(page, messages) {
    const fixtures = {
        '/api/auth/check': { authenticated: true, authEnabled: false },
        // 长对话由 page.evaluate 注入 app.loadChatHistory，不依赖已下线的旧 chat/history 入口。
        '/api/sessions': [],
        '/api/config/agent': { workspacePath: '/app/working' },
        '/api/providers': [],
        '/api/models': [],
        '/api/config/model': { provider: 'openai', model: 'gpt-4o' }
    };
    await page.route('**/api/**', route => {
        const pathname = new URL(route.request().url()).pathname;
        const body = fixtures[pathname];
        return route.fulfill({
            status: 200,
            contentType: 'application/json',
            body: JSON.stringify(body === undefined ? {} : body)
        });
    });
}

/** 采集主线程长任务与帧间隔。 */
const OBSERVER_SOURCE = `
window.__perf = { tasks: [], frames: [] };
try {
    new PerformanceObserver(list => {
        for (const entry of list.getEntries()) {
            window.__perf.tasks.push(Math.round(entry.duration * 100) / 100);
        }
    }).observe({ entryTypes: ['longtask'] });
} catch (error) { /* 浏览器不支持 longtask 时仅用帧间隔 */ }
`;

async function measureTheme(browser, theme, messages) {
    const context = await browser.newContext({ viewport: VIEWPORT });
    const page = await context.newPage();
    // 外观偏好使用 glados_appearance v2（旧 glados_theme 仅剩迁移读取，已弃用）。
    await page.addInitScript(value => {
        try { localStorage.setItem('glados_appearance', JSON.stringify(value)); } catch (_) { /* 忽略 */ }
    }, theme === 'dark' ? { version: 2, colorScheme: 'dark', minimalAppearance: false }
        : theme === 'minimal' ? { version: 2, colorScheme: 'light', minimalAppearance: true }
            : { version: 2, colorScheme: 'light', minimalAppearance: false });
    await page.addInitScript(OBSERVER_SOURCE);
    await installFixtures(page, messages);
    await page.goto(`http://127.0.0.1:${PORT}/index.html`, { waitUntil: 'load' });
    await page.waitForTimeout(800);
    await page.evaluate(() => { window.location.hash = '#chat'; });
    await page.waitForFunction(() => typeof window.app?.loadChatHistory === 'function', null, { timeout: 15000 });
    // 走应用自身的渲染路径注入长对话，避免测量到一个测试专用的渲染实现。
    await page.evaluate(history => window.app.loadChatHistory(history), messages);
    await page.waitForFunction(() => document.querySelectorAll('.message').length > 1, null, { timeout: 20000 });
    await page.waitForTimeout(600);

    const messageCount = await page.locator('.message').count();

    // 1) 输入反馈：连续输入一段中文，测量每次按键到下一帧的耗时
    const inputLatency = await page.evaluate(async () => {
        const input = document.getElementById('chatInput');
        if (!input) return null;
        input.focus();
        const samples = [];
        const text = '这是一段用于测量输入延迟的文本内容';
        for (const char of text) {
            const started = performance.now();
            input.value += char;
            input.dispatchEvent(new Event('input', { bubbles: true }));
            await new Promise(resolve => requestAnimationFrame(() => resolve()));
            samples.push(performance.now() - started);
        }
        input.value = '';
        samples.sort((a, b) => a - b);
        return {
            median: Math.round(samples[Math.floor(samples.length / 2)] * 100) / 100,
            p95: Math.round(samples[Math.floor(samples.length * 0.95)] * 100) / 100
        };
    });

    // 2) 长对话滚动：连续滚到底再回顶，记录帧间隔
    const scroll = await page.evaluate(async () => {
        const container = document.querySelector('.chat-messages');
        if (!container) return null;
        const frames = [];
        let previous = performance.now();
        const step = () => {
            const now = performance.now();
            frames.push(now - previous);
            previous = now;
        };
        const maxScroll = container.scrollHeight - container.clientHeight;
        for (let index = 0; index <= 20; index += 1) {
            container.scrollTop = Math.round((maxScroll * index) / 20);
            await new Promise(resolve => requestAnimationFrame(() => { step(); resolve(); }));
        }
        for (let index = 20; index >= 0; index -= 1) {
            container.scrollTop = Math.round((maxScroll * index) / 20);
            await new Promise(resolve => requestAnimationFrame(() => { step(); resolve(); }));
        }
        frames.sort((a, b) => a - b);
        return {
            frames: frames.length,
            medianFrameMs: Math.round(frames[Math.floor(frames.length / 2)] * 100) / 100,
            p95FrameMs: Math.round(frames[Math.floor(frames.length * 0.95)] * 100) / 100
        };
    });

    // 3) 持续流式输出：连续追加增量文本，记录长任务
    const streaming = await page.evaluate(async () => {
        const container = document.querySelector('.chat-messages');
        if (!container) return null;
        window.__perf.tasks.length = 0;
        const bubble = document.createElement('div');
        bubble.className = 'message assistant';
        const body = document.createElement('div');
        body.className = 'message-content';
        bubble.appendChild(body);
        container.appendChild(bubble);
        const started = performance.now();
        for (let index = 0; index < 240; index += 1) {
            body.textContent += '流式增量文本片段。';
            await new Promise(resolve => requestAnimationFrame(resolve));
        }
        const elapsed = performance.now() - started;
        const tasks = window.__perf.tasks.slice();
        const median = tasks.length ? tasks.slice().sort((a, b) => a - b)[Math.floor(tasks.length / 2)] : 0;
        return {
            chunks: 240,
            elapsedMs: Math.round(elapsed),
            longTaskCount: tasks.length,
            longestTaskMs: tasks.length ? Math.max(...tasks) : 0,
            medianTaskMs: Math.round(median * 100) / 100
        };
    });

    await context.close();
    return {
        theme,
        messageCount,
        inputLatency,
        scroll,
        streaming
    };
}

function median(values) {
    const sorted = values.slice().sort((a, b) => a - b);
    return sorted[Math.floor(sorted.length / 2)];
}

function summarize(runs) {
    const byTheme = {};
    for (const theme of THEMES) {
        const rows = runs.filter(run => run.theme === theme);
        if (!rows.length) continue;
        const pick = (pathFn) => rows.map(pathFn).filter(value => typeof value === 'number' && Number.isFinite(value));
        byTheme[theme] = {
            rounds: rows.length,
            inputMedianMs: pick(row => row.inputLatency && row.inputLatency.median),
            scrollP95FrameMs: pick(row => row.scroll && row.scroll.p95FrameMs),
            streamingMedianTaskMs: pick(row => row.streaming && row.streaming.medianTaskMs),
            streamingLongTasks: pick(row => row.streaming && row.streaming.longTaskCount)
        };
    }
    return byTheme;
}

async function main() {
    if (!fs.existsSync(WEB_ROOT)) {
        console.error('[measure] 未找到 Web 资源目录: ' + WEB_ROOT);
        process.exit(1);
    }
    const server = await startServer();
    const browser = await chromium.launch();
    const messages = buildConversation(TURNS);
    const runs = [];

    // 交错主题顺序：每轮旋转起点，避免固定顺序把缓存/GC 影响算到某个主题上。
    for (let round = 0; round < ROUNDS; round += 1) {
        for (let offset = 0; offset < THEMES.length; offset += 1) {
            const theme = THEMES[(round + offset) % THEMES.length];
            const result = await measureTheme(browser, theme, messages);
            runs.push(result);
            console.error(`[measure] round ${round + 1} ${theme} 完成`);
        }
    }

    const summary = summarize(runs);
    const report = {
        measuredAt: new Date().toISOString(),
        webRoot: path.relative(ROOT, WEB_ROOT),
        viewport: VIEWPORT,
        rounds: ROUNDS,
        conversationTurns: TURNS,
        themeOrder: 'round-robin 交错，避免固定顺序偏差',
        limitations: [
            'longtask / requestAnimationFrame 采样，不等同 INP、整机 CPU 或真人每键延迟',
            '受缓存、GC 与后台轮询影响，仅用于同条件前后对照',
            '未覆盖 GPU、耗电与多标签页后台场景'
        ],
        perTheme: summary,
        raw: runs
    };
    console.log(JSON.stringify(report, null, 2));

    await browser.close();
    server.close();
}

main().catch(error => {
    console.error(error);
    process.exit(1);
});
