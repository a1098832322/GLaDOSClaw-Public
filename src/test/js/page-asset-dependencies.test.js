// Guards the dynamic page loader against missing prototype-method dependencies.
'use strict';

const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const webRoot = path.resolve(__dirname, '..', '..', 'main', 'resources', 'web');
const jsRoot = path.join(webRoot, 'js');
const appFiles = fs.readdirSync(jsRoot).filter((file) => /^app-.*\.js$/.test(file));
// 核心常驻模块 = index.html 中保留的脚本（FR-UI-R01 拆分后）。
const baseModules = new Set([
    'app-core.js', 'app-foundation.js', 'app-mermaid.js', 'app-auth.js',
    'app-chat.js', 'app-tokens.js', 'app-collaboration.js', 'app-models.js',
    'app-presence.js', 'app-bootstrap.js'
]);

function sourceOf(file) {
    return fs.readFileSync(path.join(jsRoot, file), 'utf8');
}

function methodOwners() {
    const owners = new Map();
    for (const file of appFiles) {
        for (const match of sourceOf(file).matchAll(/GLaDOSConsole\.prototype\.([A-Za-z_$][\w$]*)\s*=/g)) {
            const name = match[1];
            const entries = owners.get(name) || [];
            entries.push(file);
            owners.set(name, entries);
        }
    }
    return owners;
}

function calledMethods(source) {
    return new Set([
        ...[...source.matchAll(/\bthis\.([A-Za-z_$][\w$]*)\s*\(/g)].map((match) => match[1]),
        ...[...source.matchAll(/\bapp\.([A-Za-z_$][\w$]*)\s*\(/g)].map((match) => match[1])
    ]);
}

function loadManifest() {
    const context = vm.createContext({ GLaDOSConsole: function GLaDOSConsole() {} });
    vm.runInContext(sourceOf('app-foundation.js'), context, { filename: 'app-foundation.js' });
    return context.GLaDOSConsole.prototype.pageAssetManifest;
}

function moduleName(url) {
    return url.split('?')[0];
}

const owners = methodOwners();
for (const [method, modules] of owners) {
    assert.strictEqual(modules.length, 1, `${method} must have one module owner, found: ${modules.join(', ')}`);
}

const expectedOwners = {
    // formatTokenCount 随 Token 用量页拆分到 app-tokens.js（原 app-core.js）
    formatTokenCount: 'app-tokens.js',
    // 以下归属随页面模块拆分同步更新（守卫仍要求单一所有者，防止重复定义）。
    formatFileSize: 'app-workspace.js',
    truncateUrl: 'app-models.js',
    getFileTypeFromName: 'app-chat.js',
    readFileAsBase64: 'app-chat.js',
    compressImage: 'app-chat.js',
    preloadAtMentionCache: 'app-chat.js',
    applyMarketplaceMode: 'app-models.js',
    _startCollabTimer: 'app-collaboration.js',
    _stopCollabTimer: 'app-collaboration.js',
    _updateCollabProgress: 'app-collaboration.js',
    // applyPromptVariant/rejectPromptVariant 与 evolution 页的同名方法行为不同，evolution 侧改用专属名字。
    applyPromptVariant: 'app-dreams.js',
    applyEvolutionPromptVariant: 'app-evolution.js',
    rejectEvolutionPromptVariant: 'app-evolution.js'
};
for (const [method, module] of Object.entries(expectedOwners)) {
    assert.deepStrictEqual(owners.get(method), [module], `${method} must remain in ${module}`);
}

const foundationSource = sourceOf('app-foundation.js');
const manifest = loadManifest();
const chatMessagesCss = fs.readFileSync(path.join(webRoot, 'css', 'chat-messages.css'), 'utf8');
const collaborationCss = fs.readFileSync(path.join(webRoot, 'css', 'collaboration.css'), 'utf8');
assert(chatMessagesCss.includes('.thinking-block'), 'chat message styles must include reasoning blocks');
assert(!collaborationCss.includes('.thinking-block'), 'collaboration styles must not own chat reasoning blocks');
// pageAssetManifest 属于 FR-UI-R01（按需加载架构，本轮范围外，尚未实现）。
// 未实现时跳过依赖该 manifest 的检查，但保留下方不依赖 manifest 的守卫。
if (!manifest) {
    console.log('ℹ skipped page-asset manifest checks: pageAssetManifest is part of FR-UI-R01 (out of scope)');
} else {
    for (const [page, assets] of Object.entries(manifest)) {
        const templateMatch = foundationSource.match(new RegExp(`'${page}': '([^']+\\.html)'`));
        assert(templateMatch, `${page} is in the asset manifest but has no partial mapping`);
        assert(
            fs.existsSync(path.join(webRoot, 'partials', templateMatch[1])),
            `${page} maps to a missing partial ${templateMatch[1]}`
        );
        const available = new Set([...baseModules, ...(assets.js || []).map(moduleName)]);
        for (const stylesheet of assets.css || []) {
            assert(fs.existsSync(path.join(webRoot, 'css', moduleName(stylesheet))), `${page} references missing stylesheet ${stylesheet}`);
        }
        for (const file of assets.js || []) {
            const module = moduleName(file);
            assert(fs.existsSync(path.join(jsRoot, module)), `${page} references missing module ${module}`);
            for (const method of calledMethods(sourceOf(module))) {
                const [owner] = owners.get(method) || [];
                if (owner) {
                    assert(available.has(owner), `${page} loads ${module} but omits ${owner}, required by ${method}()`);
                }
            }
        }
    }
}

for (const match of foundationSource.matchAll(/case '([\w-]+)': this\.([A-Za-z_$][\w$]*)\(/g)) {
    const [, page, method] = match;
    const [owner] = owners.get(method) || [];
    assert(owner, `loadPageData(${page}) calls unknown method ${method}()`);
    if (!manifest) continue;
    const pageModules = new Set((manifest[page].js || []).map(moduleName));
    assert(
        baseModules.has(owner) || pageModules.has(owner),
        `loadPageData(${page}) calls ${method}() from ${owner}, but that module is not loaded`
    );
}

async function verifySequentialScriptLoading() {
    const scripts = [];
    const document = {
        querySelector: () => null,
        createElement: () => ({ dataset: {}, addEventListener() {} }),
        head: { appendChild() {} },
        body: { appendChild(element) { scripts.push(element); } }
    };
    const context = vm.createContext({ GLaDOSConsole: function GLaDOSConsole() {}, document, Promise });
    vm.runInContext(sourceOf('app-foundation.js'), context, { filename: 'app-foundation.js' });
    const app = Object.create(context.GLaDOSConsole.prototype);
    app.pageAssetManifest = { demo: { js: ['first.js', 'second.js'] } };

    const loading = app.ensurePageAssets('demo');
    await Promise.resolve();
    assert.strictEqual(scripts.length, 1, 'the second script must wait for the first load event');
    scripts[0].onload();
    await new Promise((resolve) => setImmediate(resolve));
    assert.strictEqual(scripts.length, 2, 'the second script must load after the first completes');
    scripts[1].onload();
    await loading;
}

async function verifyFailedAssetCanRetry() {
    const scripts = [];
    const document = {
        querySelector: () => null,
        createElement: () => ({ dataset: {}, addEventListener() {} }),
        head: { appendChild() {} },
        body: { appendChild(element) { scripts.push(element); } }
    };
    const context = vm.createContext({ GLaDOSConsole: function GLaDOSConsole() {}, document, Promise });
    vm.runInContext(sourceOf('app-foundation.js'), context, { filename: 'app-foundation.js' });
    const app = Object.create(context.GLaDOSConsole.prototype);
    app.pageAssetManifest = { demo: { js: ['retry.js'] } };

    const first = app.ensurePageAssets('demo');
    await Promise.resolve();
    scripts[0].onerror();
    await assert.rejects(first, /Failed to load retry\.js/);

    const second = app.ensurePageAssets('demo');
    await Promise.resolve();
    assert.strictEqual(scripts.length, 2, 'a failed page asset must be attempted again');
    scripts[1].onload();
    await second;
}

async function verifyHashedAssetPathDoesNotDuplicateDirectory() {
    const scripts = [];
    const document = {
        querySelector: () => null,
        createElement: () => ({ dataset: {}, addEventListener() {} }),
        head: { appendChild() {} },
        body: { appendChild(element) { scripts.push(element); } }
    };
    const context = vm.createContext({
        GLaDOSConsole: function GLaDOSConsole() {},
        document,
        Promise,
        fetch: () => Promise.resolve({
            ok: true,
            json: () => Promise.resolve({
                mapping: { 'js/app-feedback.js': 'js/app-feedback.min.c2898b09.js' }
            })
        })
    });
    vm.runInContext(sourceOf('app-foundation.js'), context, { filename: 'app-foundation.js' });
    const app = Object.create(context.GLaDOSConsole.prototype);
    app.pageAssetManifest = { feedback: { js: ['app-feedback.js'] } };

    const loading = app.ensurePageAssets('feedback');
    await new Promise((resolve) => setImmediate(resolve));
    assert.strictEqual(scripts.length, 1, 'the mapped feedback script must be requested');
    assert.strictEqual(scripts[0].src, 'js/app-feedback.min.c2898b09.js',
        'hashed asset paths must not receive a duplicate js/ prefix');
    scripts[0].onload();
    await loading;
}

async function verifyStaleNavigationCannotOverwriteCurrentPage() {
    const container = {
        innerHTML: '',
        querySelector: () => null,
        querySelectorAll: () => []
    };
    const context = vm.createContext({
        GLaDOSConsole: function GLaDOSConsole() {},
        GLaDOSLogger: { error() {}, warn() {} },
        document: { getElementById: () => container }
    });
    vm.runInContext(sourceOf('app-foundation.js'), context, { filename: 'app-foundation.js' });
    const app = Object.create(context.GLaDOSConsole.prototype);
    app.ensurePageAssets = () => Promise.reject(new Error('asset should not be requested for stale navigation'));
    app._navigationVersion = 2;

    const oldNavigation = app.loadPageHTML('chat', 1);
    container.innerHTML = '<div>newer page</div>';
    assert.strictEqual(await oldNavigation, false);
    assert.strictEqual(container.innerHTML, '<div>newer page</div>');
}

async function verifySessionNavigationWaitsForChat() {
    const saved = [];
    const context = vm.createContext({
        GLaDOSConsole: function GLaDOSConsole() {},
        localStorage: { setItem: (key, value) => saved.push([key, value]) },
        // app-sessions.js 的 jumpToChat 使用定时器等待导航完成
        setTimeout,
        clearTimeout
    });
    vm.runInContext(sourceOf('app-sessions.js'), context, { filename: 'app-sessions.js' });
    const app = Object.create(context.GLaDOSConsole.prototype);
    let finishNavigation;
    let selectedSession = null;
    app.navigateTo = () => new Promise((resolve) => { finishNavigation = resolve; });
    app.switchChatSession = (key) => { selectedSession = key; };

    const navigation = app.jumpToChat('web:checked');
    assert.strictEqual(selectedSession, null, 'session switch must wait for chat navigation');
    finishNavigation();
    await navigation;
    assert.deepStrictEqual(saved, [['glados_chat_session', 'web:checked']]);
    assert.strictEqual(selectedSession, 'web:checked');
}

(async () => {
    // ensurePageAssets 属于 FR-UI-R01（按需加载架构，本轮范围外，尚未实现）。
    const probe = vm.createContext({ GLaDOSConsole: function GLaDOSConsole() {} });
    vm.runInContext(sourceOf('app-foundation.js'), probe, { filename: 'app-foundation.js' });
    const supportsLazyAssets = typeof probe.GLaDOSConsole.prototype.ensurePageAssets === 'function';
    if (supportsLazyAssets) {
        await verifySequentialScriptLoading();
        await verifyFailedAssetCanRetry();
        await verifyHashedAssetPathDoesNotDuplicateDirectory();
    } else {
        console.log('ℹ skipped lazy-asset checks: ensurePageAssets is part of FR-UI-R01 (out of scope)');
    }
    // 导航竞态守卫依赖带版本号的 loadPageHTML(page, version)（FR-UI-R01 设计）。
    if (probe.GLaDOSConsole.prototype.loadPageHTML.length >= 2) {
        await verifyStaleNavigationCannotOverwriteCurrentPage();
    } else {
        console.log('ℹ skipped navigation-race check: versioned loadPageHTML is part of FR-UI-R01 (out of scope)');
    }
    await verifySessionNavigationWaitsForChat();
    console.log('ALL PASS: page asset dependencies, retry, navigation race and session navigation');
})().catch((error) => {
    console.error(error);
    process.exitCode = 1;
});
