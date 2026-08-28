// 前端分层回归：不依赖浏览器/第三方 npm 包，检查页面装载契约和关键交互源码。
// 真实浏览器可在 CI 的 Playwright/人工环境中继续执行；这些断言保证基础契约先在每次提交时门禁。
'use strict';

const assert = require('assert');
const fs = require('fs');
const path = require('path');
const childProcess = require('child_process');

const webRoot = path.resolve(__dirname, '..', '..', 'main', 'resources', 'web');
const index = fs.readFileSync(path.join(webRoot, 'index.html'), 'utf8');
const chat = fs.readFileSync(path.join(webRoot, 'js', 'app-chat.js'), 'utf8');
const marketplace = fs.readFileSync(path.join(webRoot, 'js', 'app-marketplace.js'), 'utf8');
const auth = fs.readFileSync(path.join(webRoot, 'js', 'app-auth.js'), 'utf8');
const plugins = fs.readFileSync(path.join(webRoot, 'js', 'app-plugins.js'), 'utf8');
const environmentPage = fs.readFileSync(path.join(webRoot, 'partials', 'settings-pages.html'), 'utf8');
const environmentApp = fs.readFileSync(path.join(webRoot, 'js', 'app-models.js'), 'utf8');
const environmentCss = fs.readFileSync(path.join(webRoot, 'css', 'config.css'), 'utf8');
const teamsApp = fs.readFileSync(path.join(webRoot, 'js', 'app-teams.js'), 'utf8');
const formsCss = fs.readFileSync(path.join(webRoot, 'css', 'forms.css'), 'utf8');
const helpTips = fs.readFileSync(path.join(webRoot, 'js', 'help-tooltips.js'), 'utf8');
const chatInputCss = fs.readFileSync(path.join(webRoot, 'css', 'chat-input.css'), 'utf8');
const guidePage = fs.readFileSync(path.join(webRoot, 'partials', 'guide.html'), 'utf8');
const guideApp = fs.readFileSync(path.join(webRoot, 'js', 'app-guide.js'), 'utf8');
const guideCss = fs.readFileSync(path.join(webRoot, 'css', 'guide.css'), 'utf8');
const repoRoot = path.resolve(webRoot, '..', '..', '..', '..');
const userGuideSource = fs.readFileSync(path.join(repoRoot, 'user_guide.md'), 'utf8');
const wikiHomeSource = fs.readFileSync(path.join(repoRoot, 'wiki', 'Home.md'), 'utf8');

function assertOrderedScripts(names) {
    let previous = -1;
    for (const name of names) {
        const position = index.indexOf(`src="js/${name}`);
        assert(position > previous, `${name} must be loaded after the previous application module`);
        previous = position;
    }
}

assertOrderedScripts(['app-core.js', 'app-foundation.js', 'app-auth.js', 'app-chat.js', 'app-tokens.js']);
for (const required of ['partials/chat.html', 'partials/head.html', 'partials/plugins.html',
    'partials/guide.html', 'css/plugins.css', 'css/guide.css', 'js/app-core.js', 'js/app-auth.js',
    'js/app-chat.js', 'js/app-plugins.js', 'js/app-guide.js']) {
    assert(fs.existsSync(path.join(webRoot, required)), `web asset is missing: ${required}`);
}

// Attachment contract: retain server path and original name/type for the model/tool layer.
assert(chat.includes('attachments: uploadedAttachments'), 'chat request must include structured attachments');
assert(chat.includes('name: pendingFiles[index]?.name'), 'attachment original filename must be preserved');
assert(chat.includes('type: pendingFiles[index]?.type'), 'attachment MIME type must be preserved');
assert(chat.includes('附件上传失败，消息未发送，请检查后重试'), 'failed uploads must notify the user and stop the send');
assert(chat.includes('const lastUserMessage = Array.isArray(messages)'), 'retry must reload the last user message');
assert(!marketplace.includes('console.log('), 'marketplace debug data must not use production console.log');

// Error and cancellation contract: 413 is actionable and abort reaches the backend and fetch.
assert(chat.includes("response.status === 413"), 'chat stream must handle HTTP 413 explicitly');
assert(chat.includes("'/api/chat/abort'"), 'cancel must notify the backend');
assert(chat.includes('this.currentAbortController.abort()'), 'cancel must abort the browser request');
assert(auth.includes("response.status === 401"), 'expired auth must clear the local session');

// ClawHub plugin install contract: consume the backend SSE stream and expose progress.
assert(plugins.includes('/api/plugins/marketplace/install-stream/'), 'plugin install must use the progress stream');
assert(plugins.includes('response.body.getReader()'), 'plugin install must consume streamed progress');
assert(plugins.includes('clawHubPluginInstallProgress'), 'plugin page must expose an install progress bar');
const pluginPage = fs.readFileSync(path.join(webRoot, 'partials', 'plugins.html'), 'utf8');
assert(pluginPage.includes('clawHubPluginInstallProgressFill'), 'plugin page must render the progress fill');

// Environment settings contract: grouped navigation, panel-backed search and one toggle per row.
for (const group of ['运行与执行', '集成与服务', '安全与治理']) {
    assert(environmentPage.includes(`environment-settings-group-label">${group}`), `environment settings must include the ${group} group`);
}
assert(environmentApp.includes('getPanelSearchText'), 'environment search must inspect panel content');
assert(environmentApp.includes('replace(/\\s+/g, \'\')'), 'environment search must ignore whitespace');
assert(environmentCss.includes('.environment-search-match'), 'environment search results must have a highlight style');
assert(!environmentPage.includes('environment-security-approval-options'), 'approval toggles must not share one row');
assert(!environmentPage.includes('environment-toggle-list environment-toggle-list-compact'), 'environment toggles must remain single-column');
assert(environmentPage.includes('>协同模式 <'), 'Harness setting must be named 协同模式');
for (const mode of ['LOOP', 'GRAPH', 'MICROKERNEL', 'MULTI_AGENT']) {
    assert(environmentPage.includes(mode), `environment settings must describe ${mode}`);
}
assert(teamsApp.includes('team-harness-mode-guide'), 'team editor must explain Harness collaboration modes');
assert(teamsApp.includes('<label>协同模式</label>'), 'team editor must use the 协同模式 label');
assert(formsCss.includes('position: fixed'), 'help tips must escape scroll container clipping');
assert(helpTips.includes('--help-tip-left'), 'help tips must calculate a viewport-safe position');
assert(environmentCss.includes('data-tooltip-placement="left"'), 'environment help tips must support right-edge placement');
assert(environmentPage.includes('跟随系统的团队广播不再自动选型'), 'Harness help must explain the disabled behavior');
for (const phrase of ['数值越大可处理的上下文越长', '开启后按设定周期运行心跳任务', '关闭后不再新增反馈数据', 'SSRF 防护会允许正常联网']) {
    assert(environmentPage.includes(phrase), `environment settings help must explain ${phrase}`);
}
assert(environmentCss.includes('.security-inline-select'), 'security select controls must use a shared width');
assert(chatInputCss.includes('--chat-control-height: 52px'), 'chat controls must use a bounded touch target height');
assert(chatInputCss.includes('min-height: var(--chat-control-height)'), 'stop button must retain the shared control height');
assert(chatInputCss.includes('max-height: var(--chat-input-max-height)'), 'chat input must cap growth on high-density displays');
assert(chatInputCss.includes('.btn-send.loading') && chatInputCss.includes('border-radius: 50%'), 'stop button must retain circular clipping');
assert(environmentPage.includes('class="environment-dependent-row" id="sub-heartbeat"'), 'heartbeat interval must be a separate configuration row');
assert(environmentPage.includes('class="environment-dependent-row" id="sub-compress"'), 'compression retention must be a separate configuration row');
assert(environmentPage.indexOf('id="cfgRequireHttpsUpdates"') > environmentPage.indexOf('id="environment-panel-external-services"'), 'HTTPS update policy must be grouped with external services');
assert(environmentApp.includes('validateUpdateUrlSecurity'), 'HTTPS update policy must validate the update URL in the form');
assert(environmentApp.includes('data-update-url-security-error'), 'invalid HTTP update URLs must show an inline explanation');
assert(environmentApp.includes("this.showToast('已开启强制 HTTPS 更新源"), 'saving must reject HTTP when HTTPS is required');
assert(environmentApp.includes("saveButton.textContent = '保存' + label"), 'environment save button must name the active settings page');
for (const panel of ['basic', 'node', 'features', 'evolution', 'harness', 'security', 'marketplace']) {
    assert(environmentApp.includes(`panelName === '${panel}'`), `environment save must support the ${panel} panel independently`);
}

// User guide: navigation comes from the guide source and the reading view remains themed and responsive.
assert(index.includes('data-page="guide"'), 'sidebar must expose the user guide entry');
assert(index.includes('src="js/app-guide.js'), 'user guide module must be loaded');
for (const group of ['control', 'agent', 'team', 'settings', 'help']) {
    assert(index.includes(`class="nav-group collapsed" data-group="${group}"`), `${group} must be collapsed on first load`);
}
assert(!index.includes('class="nav-group collapsed" data-group="chat"'), 'chat must remain expanded on first load');
const foundation = fs.readFileSync(path.join(webRoot, 'js', 'app-foundation.js'), 'utf8');
assert(foundation.includes("classList.remove('collapsed')"), 'the active page must expand its parent navigation group');
assert(foundation.includes("help: 'help'"), 'help group must not reuse the guide icon');
assert(foundation.includes('help-icon-gradient') && foundation.includes('guide-icon-gradient'), 'light help and guide icons must use distinct gradients');
assert(foundation.includes('feGaussianBlur'), 'light help and guide icons must include a soft halo blur');
assert(guidePage.includes('guideNavigation') && guidePage.includes('guideArticleContent'), 'guide page must provide navigation and reading regions');
assert(guideApp.includes("/docs/user_guide.md"), 'guide must load the root user guide source');
assert(guideApp.includes('parseNavigation'), 'guide navigation must be derived from the guide index');
assert(guideApp.includes('resolveGuidePath'), 'all rendered guide links must resolve inside the console');
assert(guideApp.includes("content.addEventListener('click'"), 'guide links must use delegated click handling');
assert(guideApp.includes("link.setAttribute('href', linkedPath)"), 'rendered guide links must have absolute documentation URLs');
assert(guideCss.includes('body.dark-theme .guide-navigation'), 'guide must define a dark theme reading surface');
assert(guideCss.includes('@media (max-width: 780px)'), 'guide must adapt its reading layout for narrow screens');
assert(!userGuideSource.includes('文档地图'), 'user guide overview must not render a duplicated document map');
assert(!wikiHomeSource.includes('文档地图'), 'wiki home must not render a duplicated document map');

// Syntax-check every maintained application script; skip vendored/minified bundles.
for (const file of fs.readdirSync(path.join(webRoot, 'js'))) {
    if (!/^app-.*\.js$/.test(file)) continue;
    const result = childProcess.spawnSync(process.execPath, ['--check', path.join(webRoot, 'js', file)], {
        encoding: 'utf8'
    });
    assert.strictEqual(result.status, 0, `${file} has a syntax error:\n${result.stderr}`);
}

console.log('ALL PASS: web asset loading, attachment metadata, 413 handling, cancellation, auth and JS syntax');
