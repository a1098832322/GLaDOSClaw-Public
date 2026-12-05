const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

/**
 * CSP 与自定义协议的一致性。
 *
 * 背景：皮肤预览缩略图通过 glados-pet:// 协议读取皮肤包内的图片。
 * 主窗口 index.html 的 CSP 若未放行该 scheme，图片会被浏览器静默拦截，
 * 表现为"缩略图永远空白"——不报错、不抛异常，仅控制台有一条 CSP 违规。
 *
 * 这类问题在单元测试和 mock 浏览器测试里都发现不了（mock 用 data URL），
 * 只有真实 Electron 渲染层才会暴露，因此用静态断言锁住配置。
 */

const RENDERER_DIR = path.join(__dirname, '..', '..', 'renderer');

function readCsp(file) {
    const html = fs.readFileSync(path.join(RENDERER_DIR, file), 'utf8');
    const match = /Content-Security-Policy"\s+content="([^"]+)"/.exec(html);
    return match ? match[1] : '';
}

function directive(csp, name) {
    const part = csp.split(';').map((item) => item.trim()).find((item) => item.startsWith(`${name} `));
    return part ? part.slice(name.length).trim().split(/\s+/) : [];
}

test('主窗口 CSP 必须放行 glados-pet: 图片', () => {
    const csp = readCsp('index.html');
    assert.ok(csp, 'index.html 应有 CSP');
    const imgSrc = directive(csp, 'img-src');
    assert.ok(
        imgSrc.includes('glados-pet:'),
        `img-src 需包含 glados-pet:，否则皮肤预览图会被拦截。当前: ${imgSrc.join(' ')}`,
    );
});

test('桌宠渲染层 CSP 仍需放行 glados-pet:', () => {
    const csp = readCsp(path.join('pet-shell', 'index.html'));
    assert.ok(csp, 'pet-shell/index.html 应有 CSP');
    assert.ok(directive(csp, 'img-src').includes('glados-pet:'));
    assert.ok(directive(csp, 'script-src').includes('glados-pet:'));
});

test('CSP 不放行宽泛的通配 scheme', () => {
    const csp = readCsp('index.html');
    const imgSrc = directive(csp, 'img-src');
    // 只应放行明确的 scheme，避免 'img-src *' 这类过度宽松配置
    assert.ok(!imgSrc.includes('*'), `img-src 不应包含通配符: ${imgSrc.join(' ')}`);
});

test('协议在 main.js 中按 standard+secure 注册', () => {
    const source = fs.readFileSync(path.join(__dirname, '..', '..', 'main', 'main.js'), 'utf8');
    assert.match(source, /registerSchemesAsPrivileged/);
    assert.match(source, /scheme:\s*'glados-pet'/);
    assert.match(source, /standard:\s*true/);
    assert.match(source, /secure:\s*true/);
});

test('主窗口加载的是 index.html（CSP 生效位置正确）', () => {
    const source = fs.readFileSync(path.join(__dirname, '..', '..', 'main', 'main.js'), 'utf8');
    assert.match(source, /'index\.html'/, 'main.js 应加载 renderer/index.html');
});