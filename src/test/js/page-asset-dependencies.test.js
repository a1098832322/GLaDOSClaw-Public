// Guards the dynamic page loader against missing prototype-method dependencies.
'use strict';

const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const webRoot = path.resolve(__dirname, '..', '..', 'main', 'resources', 'web');
const jsRoot = path.join(webRoot, 'js');
const appFiles = fs.readdirSync(jsRoot).filter((file) => /^app-.*\.js$/.test(file));
const baseModules = new Set(['app-core.js', 'app-foundation.js', 'app-mermaid.js', 'app-auth.js']);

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
    formatTokenCount: 'app-core.js',
    formatFileSize: 'app-core.js',
    truncateUrl: 'app-core.js',
    getFileTypeFromName: 'app-foundation.js',
    readFileAsBase64: 'app-foundation.js',
    compressImage: 'app-foundation.js',
    preloadAtMentionCache: 'app-foundation.js',
    applyMarketplaceMode: 'app-foundation.js',
    _startCollabTimer: 'app-chat.js',
    _stopCollabTimer: 'app-chat.js',
    _updateCollabProgress: 'app-chat.js'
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

for (const match of foundationSource.matchAll(/case '([\w-]+)': this\.([A-Za-z_$][\w$]*)\(/g)) {
    const [, page, method] = match;
    const [owner] = owners.get(method) || [];
    assert(owner, `loadPageData(${page}) calls unknown method ${method}()`);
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
    let failOldNavigation;
    app.ensurePageAssets = () => new Promise((resolve, reject) => { failOldNavigation = reject; });
    app._navigationVersion = 2;

    const oldNavigation = app.loadPageHTML('chat', 1);
    container.innerHTML = '<div>newer page</div>';
    failOldNavigation(new Error('stale asset failure'));
    assert.strictEqual(await oldNavigation, false);
    assert.strictEqual(container.innerHTML, '<div>newer page</div>');
}

async function verifySessionNavigationWaitsForChat() {
    const saved = [];
    const context = vm.createContext({
        GLaDOSConsole: function GLaDOSConsole() {},
        localStorage: { setItem: (key, value) => saved.push([key, value]) }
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
    await verifySequentialScriptLoading();
    await verifyFailedAssetCanRetry();
    await verifyStaleNavigationCannotOverwriteCurrentPage();
    await verifySessionNavigationWaitsForChat();
    console.log('ALL PASS: page asset dependencies, retry, navigation race and session navigation');
})().catch((error) => {
    console.error(error);
    process.exitCode = 1;
});
