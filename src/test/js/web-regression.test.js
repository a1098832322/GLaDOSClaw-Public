// 前端分层回归：不依赖浏览器/第三方 npm 包，检查页面装载契约和关键交互源码。
// 真实浏览器可在 CI 的 Playwright/人工环境中继续执行；这些断言保证基础契约先在每次提交时门禁。
'use strict';

const assert = require('assert');
const fs = require('fs');
const path = require('path');
const childProcess = require('child_process');

const webRoot = path.resolve(__dirname, '..', '..', 'main', 'resources', 'web');
const index = fs.readFileSync(path.join(webRoot, 'index.html'), 'utf8');
const foundation = fs.readFileSync(path.join(webRoot, 'js', 'app-foundation.js'), 'utf8');
const chat = fs.readFileSync(path.join(webRoot, 'js', 'app-chat.js'), 'utf8');
const chatPage = fs.readFileSync(path.join(webRoot, 'partials', 'chat.html'), 'utf8');
const teamPage = fs.readFileSync(path.join(webRoot, 'partials', 'agent-pages.html'), 'utf8');
const teamsApp = fs.readFileSync(path.join(webRoot, 'js', 'app-teams.js'), 'utf8');
const evolution = fs.readFileSync(path.join(webRoot, 'js', 'app-evolution.js'), 'utf8');
const marketplace = fs.readFileSync(path.join(webRoot, 'js', 'app-marketplace.js'), 'utf8');
const auth = fs.readFileSync(path.join(webRoot, 'js', 'app-auth.js'), 'utf8');
const plugins = fs.readFileSync(path.join(webRoot, 'js', 'app-plugins.js'), 'utf8');
const environmentPage = fs.readFileSync(path.join(webRoot, 'partials', 'settings-pages.html'), 'utf8');
const environmentApp = fs.readFileSync(path.join(webRoot, 'js', 'app-models.js'), 'utf8');
const environmentCss = fs.readFileSync(path.join(webRoot, 'css', 'config.css'), 'utf8');
const formsCss = fs.readFileSync(path.join(webRoot, 'css', 'forms.css'), 'utf8');
const helpTips = fs.readFileSync(path.join(webRoot, 'js', 'help-tooltips.js'), 'utf8');
const chatInputCss = fs.readFileSync(path.join(webRoot, 'css', 'chat-input.css'), 'utf8');
const chatMessagesCss = fs.readFileSync(path.join(webRoot, 'css', 'chat-messages.css'), 'utf8');
const toolCallsCss = fs.readFileSync(path.join(webRoot, 'css', 'tool-calls.css'), 'utf8');
const guidePage = fs.readFileSync(path.join(webRoot, 'partials', 'guide.html'), 'utf8');
const guideApp = fs.readFileSync(path.join(webRoot, 'js', 'app-guide.js'), 'utf8');
const guideCss = fs.readFileSync(path.join(webRoot, 'css', 'guide.css'), 'utf8');
const teamDeploymentPage = fs.readFileSync(path.join(webRoot, 'partials', 'team-deployment.html'), 'utf8');
const teamDeploymentApp = fs.readFileSync(path.join(webRoot, 'js', 'app-team-deployment.js'), 'utf8');
const teamDeploymentCss = fs.readFileSync(path.join(webRoot, 'css', 'team-deployment.css'), 'utf8');
const channelsApp = fs.readFileSync(path.join(webRoot, 'js', 'app-channels.js'), 'utf8');
const evolutionPage = fs.readFileSync(path.join(webRoot, 'partials', 'evolution-review.html'), 'utf8');
const evolutionCss = fs.readFileSync(path.join(webRoot, 'css', 'evolution-review.css'), 'utf8');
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
assert(foundation.includes("'md', 'markdown'"), 'Markdown extensions must be accepted by the web attachment policy');
assert(chat.includes("'md': 'text/markdown'"), 'Markdown MIME type must be inferred by the web attachment flow');
assert(chatPage.includes('id="imageUpload"') && chatPage.includes('.md,.markdown'), 'main chat file input must accept Markdown');
assert(teamPage.includes('id="teamFileInput"') && teamPage.includes('.md,.markdown'), 'team chat file input must accept Markdown');
assert(chat.includes('附件上传失败，消息未发送，请检查后重试'), 'failed uploads must notify the user and stop the send');
assert(chat.includes('const lastUserMessage = Array.isArray(messages)'), 'retry must reload the last user message');
assert(!marketplace.includes('console.log('), 'marketplace debug data must not use production console.log');

// Session display preferences must survive browser cache clearing by using
// the authenticated server-side session metadata API.
assert(chat.includes("'/preferences'"), 'chat preferences must use the server API');
assert(chat.includes('updateSessionPreference'), 'chat must persist session preferences');
assert(!chat.includes("localStorage.setItem('glados_star_"), 'starred state must not be written to localStorage');
assert(!chat.includes("localStorage.setItem('glados_pin_"), 'pinned state must not be written to localStorage');

// Prompt review contract: rollback is a visible page-level action, while the
// list remains limited to pending variants and refreshes after decisions.
assert(evolutionPage.includes('data-app-action="rollbackPromptOptimization"'), 'Prompt review must expose rollback');
assert(evolution.includes("'/api/reflection/prompt-variants/rollback'"), 'Prompt review must call the rollback API');
assert(evolution.includes('this.loadEvolutionReviewBadge()'), 'Prompt decisions must refresh the review badge');
assert(evolutionCss.includes('.evolution-section-actions'), 'Prompt review actions must have a responsive action group');
// §5.6：待决策徽标只挂在记忆与梦境导航项上；运行维护分组头不再镜像同一总数
assert(!index.includes('id="operationsReviewBadge"'), 'operations group must not duplicate the review badge');
assert(foundation.includes('startEvolutionReviewBadgeRefresh'), 'review badge must refresh outside the review page');
assert(foundation.includes('30 * 1000'), 'review badge must refresh periodically');
assert(foundation.includes("'dreamsReviewBadge'"), 'the single decision badge must live on the dreams nav item');
assert(foundation.includes('待决策'), 'badge label must say decision, not review');

// Error and cancellation contract: 413 is actionable and abort reaches the backend and fetch.
assert(chat.includes("response.status === 413"), 'chat stream must handle HTTP 413 explicitly');
assert(chat.includes("'/api/chat/abort'"), 'cancel must notify the backend');
assert(chat.includes('this.currentAbortController.abort()'), 'cancel must abort the browser request');
assert(auth.includes("response.status === 401"), 'expired auth must clear the local session');
assert(chat.includes('普通只读任务同样需要完成这一步人工确认'), 'recovery retries must explain confirmation for read-only tasks');
assert(chat.includes('recoveryConfirmed'), 'recovery retry must send an explicit confirmation flag');
assert(chat.includes("RECOVERY_REQUIRED: '待人工确认'"), 'recovery task status must be explicit in the task dock');
assert(!chat.includes('message-model-copy'), 'model footer must not expose a copy-model-info action');
assert(!chatMessagesCss.includes('.message-model-copy'), 'copy-model-info styles must be removed');
assert(chat.includes('/execution-details/'), 'execution details must load through the protected paged endpoint');
assert(chat.includes('semanticPhase'), 'skill activity rendering must use an explicit semantic phase');
for (const selector of ['.execution-summary-header', '.execution-event-toggle', '.execution-summary-search', '.execution-summary-more']) {
    assert(toolCallsCss.includes(selector) && toolCallsCss.slice(toolCallsCss.indexOf(selector), toolCallsCss.indexOf(selector) + 500).includes('min-height: 44px'),
        `${selector} must keep a 44px touch target`);
}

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
for (const phrase of ['数值越大上下文更完整', '开启后按设定周期检查工作区、待办事项和潜在问题', '关闭后不再新增反馈数据', '四组设置决定一个操作如何被授权']) {
    assert(environmentPage.includes(phrase), `environment settings help must explain ${phrase}`);
}
assert(environmentCss.includes('.security-inline-select'), 'security select controls must use a shared width');
assert(chatInputCss.includes('--chat-control-height: 52px'), 'chat controls must use a bounded touch target height');
for (const control of ['chatThinkingEnabled', 'chatThinkingLevel', 'chatReasoningStatus']) {
    assert(chatPage.includes(`id="${control}"`), `main chat must render ${control}`);
}
// R-NEW-04 / d0ea2b6 对齐方案（C）：团队对话框有意移除本轮思考设置——思考能力
// 归成员模型配置管理，团队广播 payload 不再携带 thinkingEnabled/thinkingLevel。
// 反向锁定该契约，防止团队级思考控件或请求级思考字段回归。
for (const control of ['teamThinkingEnabled', 'teamThinkingLevel', 'teamReasoningControls', 'teamReasoningStatus']) {
    assert(!teamPage.includes(`id="${control}"`), `team composer must not ship ${control} (对齐方案 C)`);
}
assert(teamPage.includes('team-chat-input-area chat-composer'), 'team input area must use the aligned chat-composer layout');
assert(!teamsApp.includes('updateTeamReasoningControls') && !teamsApp.includes('getTeamReasoningSelection'),
    'team-level reasoning selection helpers must stay removed');
assert(!teamsApp.includes('payload.thinkingEnabled') && !teamsApp.includes('payload.thinkingLevel'),
    'team broadcast payload must not carry request-level thinking fields');
assert(chat.includes('loadChatReasoningControls'), 'main chat must load active model reasoning capabilities');
assert(chat.includes('updateChatReasoningLevelState'), 'main chat reasoning level must follow the thinking toggle');
assert(chat.includes('当前模型未声明思考能力'), 'main chat must explain why reasoning controls are disabled');
assert(chatInputCss.includes('min-height: var(--chat-control-height)'), 'send button must retain the shared control height');
assert(chatInputCss.includes('max-height: var(--chat-input-max-height)'), 'chat input must cap growth on high-density displays');
assert(chatInputCss.includes('.btn-send.loading') && chatInputCss.includes('border-radius: 50%'), 'chat action button must retain circular clipping');
assert(environmentPage.includes('class="environment-dependent-row" id="sub-heartbeat"'), 'heartbeat interval must be a separate configuration row');
assert(environmentPage.includes('class="environment-dependent-row" id="sub-compress"'), 'compression retention must be a separate configuration row');
assert(environmentPage.includes('id="cfgCompressIntensity"'), 'compression detail intensity must be configurable');
assert(environmentApp.includes('compressIntensity'), 'compression detail intensity must be loaded and saved');
// 配置加密分享：设置页必须能直达独立离线解密器；该面板不允许出现可保存字段。
const toolsPanelStart = environmentPage.indexOf(
    '<section class="environment-settings-panel" id="environment-panel-tools"');
assert(toolsPanelStart >= 0, 'settings must expose the config share tools panel');
assert(environmentPage.includes('href="/share-decrypt.html"'), 'tools panel must link to the offline decryptor');
const toolsPanelHtml = environmentPage.slice(
    toolsPanelStart, environmentPage.indexOf('</section>', toolsPanelStart));
assert(!/<(input|select|textarea)\b/.test(toolsPanelHtml), 'share tools panel must not contain saveable fields');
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
// FR-UI-R01：guide 模块改为按需加载——不在 index.html，但必须在 pageAssetManifest 中登记
assert(!index.includes('src="js/app-guide.js'), 'lazy guide module must NOT be eagerly loaded from index.html');
assert(fs.readFileSync(path.join(webRoot, 'js', 'app-foundation.js'), 'utf8')
    .includes("guide: { js: ['app-guide.js'] }"), 'guide module must be registered in the page asset manifest');
assert(fs.readFileSync(path.join(webRoot, 'js', 'app-foundation.js'), 'utf8')
    .includes("dreams: 'dreams'"), 'light menu must provide an icon for the memory/dreams page');
// R-NEW-02 同步（000c2a5 起左侧菜单默认全部展开）：任何分组首次加载都不得折叠。
for (const group of ['workbench', 'ai-capabilities', 'configuration', 'operations', 'help']) {
    assert(!index.includes(`class="nav-group collapsed" data-group="${group}"`), `${group} must be expanded on first load`);
}
assert(!index.includes('class="nav-group collapsed"'), 'no navigation group may ship collapsed on first load');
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
assert(index.includes('data-page="team-deployment"'), 'sidebar must expose the human team deployment entry');
assert(teamDeploymentPage.includes('teamDeploymentEnabled'), 'human team page must expose the deployment toggle');
assert(teamDeploymentPage.includes('teamUsersBody') && teamDeploymentPage.includes('teamRolesGrid'), 'human team page must expose member and role sections');
assert(teamDeploymentApp.includes("'/api/team/config'"), 'human team page must use the team config API');
assert(teamDeploymentApp.includes("'/api/team/users'"), 'human team page must support creating users');
assert(teamDeploymentApp.includes('identitySource'), 'human team editor must expose identity source');
assert(teamDeploymentCss.includes('@media (max-width: 720px)'), 'human team page must adapt to narrow screens');
assert(channelsApp.includes('/pairing/approve'), 'channel page must expose pairing approval');
assert(channelsApp.includes('/pairing/revoke'), 'channel page must expose pairing revoke');
assert(channelsApp.includes('/pairing/reject'), 'channel page must expose rejecting pending pairings');
assert(channelsApp.includes('pairingSelectAll'), 'channel page must support selecting pending pairings');
assert(!userGuideSource.includes('文档地图'), 'user guide overview must not render a duplicated document map');
assert(!wikiHomeSource.includes('文档地图'), 'wiki home must not render a duplicated document map');

// V-07：页面请求生命周期契约。
// 每个 guardedRequest 的 key 前缀都必须被某个页面的 teardown 覆盖，
// 否则该请求在离页后不会被取消；反过来，注册了前缀却没人用的条目是死配置。
{
    const vm = require('vm');
    // 把所有页面模块都装进同一个上下文：pagePollerStops 会按"方法是否真的存在"
    // 过滤，只加载 foundation 会让所有页面级停止方法都被误判为缺失。
    const context = vm.createContext({
        GLaDOSConsole: function GLaDOSConsole() {},
        console,
        document: { addEventListener() {}, getElementById() { return null; }, querySelector() { return null; }, querySelectorAll() { return []; } },
        window: { addEventListener() {}, matchMedia() { return { matches: false, addEventListener() {} }; } },
        localStorage: { getItem() { return null; }, setItem() {}, removeItem() {} },
        fetch: () => Promise.reject(new Error('no network in this guard'))
    });
    context.globalThis = context;
    // app-init.js / app-bootstrap.js 会在装载时直接 new GLaDOSConsole 并启动整个应用，
    // 这里只要模块定义，跳过这两个引导脚本。
    const BOOTSTRAP_FILES = new Set(['app-init.js', 'app-bootstrap.js']);
    for (const file of fs.readdirSync(path.join(webRoot, 'js'))) {
        if (!/^app-.*\.js$/.test(file) || BOOTSTRAP_FILES.has(file)) continue;
        vm.runInContext(fs.readFileSync(path.join(webRoot, 'js', file), 'utf8'), context, { filename: file });
    }
    // app-core.js 用 `class GLaDOSConsole` 声明，类声明落在脚本的词法作用域里，
    // 会遮蔽 context 上的同名属性；必须回脚本里求值才能拿到真正的原型。
    const proto = vm.runInContext('GLaDOSConsole.prototype', context);

    assert.strictEqual(typeof proto.teardownPage, 'function', 'leaving a page must run a single teardown');
    assert(foundation.includes('this.teardownPage(this.currentPage)'),
        'navigateTo must tear down the page being left');

    // teardown 必须同时做两件事：停轮询 + 取消在途请求。
    const teardownSource = foundation.slice(foundation.indexOf('GLaDOSConsole.prototype.teardownPage'));
    const teardownBody = teardownSource.slice(0, teardownSource.indexOf('\n};'));
    assert(teardownBody.includes('pagePollerStops'), 'teardown must stop the page pollers');
    assert(teardownBody.includes('cancelGuardedRequests'), 'teardown must cancel in-flight page requests');

    const pages = Object.keys(proto.pageAssetManifest || {});
    assert(pages.length > 0, 'page asset manifest must exist for the lifecycle contract');

    const registeredPrefixes = new Set();
    for (const page of pages) {
        const keys = proto.pageRequestKeys(page);
        for (const pattern of keys) {
            assert(pattern.endsWith(':*'), `${page} request key must be a prefix pattern, got ${pattern}`);
            registeredPrefixes.add(pattern.slice(0, -1));
        }
        // 页面里声明的轮询停止方法必须真实存在，否则 teardown 会静默漏停。
        for (const stop of proto.pagePollerStops(page)) {
            assert.strictEqual(typeof proto[stop], 'function',
                `${page} declares poller stop ${stop}() but no module defines it`);
        }
    }

    // 收集所有模块里的 guardedRequest key 前缀。
    // key 既可能是字面量，也可能是文件内的常量（如 app-security-audit.js 的
    // PAGE_KEY），这里把 `const X = '...'` 一并解析出来，避免漏检。
    const usedPrefixes = new Map();
    const record = (prefix, file) => {
        if (!usedPrefixes.has(prefix)) usedPrefixes.set(prefix, new Set());
        usedPrefixes.get(prefix).add(file);
    };
    for (const file of fs.readdirSync(path.join(webRoot, 'js'))) {
        if (!/^app-.*\.js$/.test(file)) continue;
        const source = fs.readFileSync(path.join(webRoot, 'js', file), 'utf8');
        const constants = new Map();
        for (const match of source.matchAll(/\b(?:const|var|let)\s+([A-Za-z_$][\w$]*)\s*=\s*'([^']*)'/g)) {
            constants.set(match[1], match[2]);
        }
        for (const match of source.matchAll(/guardedRequest\(\s*([^,]+),/g)) {
            const raw = match[1].trim();
            let key = null;
            const literal = raw.match(/^'([^']*)'$/);
            if (literal) {
                key = literal[1];
            } else {
                const identifier = raw.match(/^([A-Za-z_$][\w$]*)/);
                if (identifier && constants.has(identifier[1])) key = constants.get(identifier[1]);
            }
            if (key) record(key.split(':')[0] + ':', file);
        }
    }
    assert(usedPrefixes.size > 0, 'the sweep must find guarded requests to check');

    for (const [prefix, files] of usedPrefixes) {
        assert(registeredPrefixes.has(prefix),
            `guardedRequest('${prefix}…') in ${[...files].join(', ')} is not covered by any page teardown`);
    }
    for (const prefix of registeredPrefixes) {
        assert(usedPrefixes.has(prefix),
            `page teardown cancels '${prefix}*' but no module ever guards a request under it`);
    }

    // 更新页进度轮询此前只在下载结束/失败时自停，离页会一直轮询下去。
    const updateApp = fs.readFileSync(path.join(webRoot, 'js', 'app-update.js'), 'utf8');
    assert(updateApp.includes('GLaDOSConsole.prototype.stopUpdateProgress'),
        'update page must expose a stop for its progress poller');
    assert(proto.pagePollerStops('update').includes('stopUpdateProgress'),
        'leaving the update page must stop the progress poller');
    assert(updateApp.includes("guardedRequest('update:progress'"),
        'update progress polling must go through the guarded request path');

    // 团队页的聊天与看板轮询此前没有对外停止入口。
    const teamsAppSource = fs.readFileSync(path.join(webRoot, 'js', 'app-teams.js'), 'utf8');
    for (const stop of ['stopTeamChatPolling', 'stopTeamTaskBoardPolling']) {
        assert(teamsAppSource.includes(`GLaDOSConsole.prototype.${stop}`),
            `teams page must expose ${stop}()`);
        assert(proto.pagePollerStops('teams').includes(stop),
            `leaving the teams page must call ${stop}()`);
    }

    // readApiError 曾被页面模块独占，导致另一个页面只能写本地回退兜底。
    assert(foundation.includes('GLaDOSConsole.prototype.readApiError'),
        'readApiError must live in the always-loaded foundation module');
    assert(!channelsApp.includes('GLaDOSConsole.prototype.readApiError'),
        'readApiError must not be owned by a page-scoped module again');
}

// N-11.2：审计页移动端保持竖排表单，但热区与焦点必须达标。
{
    const auditCss = fs.readFileSync(path.join(webRoot, 'css', 'security-audit.css'), 'utf8');
    const touchBlock = auditCss.slice(auditCss.indexOf('(pointer: coarse)'));
    assert(touchBlock.length > 0, 'audit page must define coarse-pointer touch sizing');
    for (const selector of ['.security-audit-filter-grid input', '.security-audit-advanced > summary',
        '.security-audit-filter-actions .btn', '.security-audit-group .btn',
        '.security-audit-pagination .btn']) {
        const at = touchBlock.indexOf(selector);
        assert(at >= 0, `${selector} must be covered by the touch-target rule`);
        assert(touchBlock.slice(at, at + 240).includes('44px'),
            `${selector} must reach a 44px touch target on touch devices`);
    }
    // 折叠摘要此前没有焦点样式，Tab 过去看不出停在哪。
    assert(auditCss.includes('.security-audit-advanced > summary:focus-visible'),
        'collapsible filter summary must show a keyboard focus ring');
    assert(auditCss.includes('.security-audit-filter-grid select:focus-visible'),
        'filter controls must show a keyboard focus ring');
    // 长模型名/会话键不能撑破筛选区。
    assert(auditCss.includes('.security-audit-scope, .security-audit-meta { overflow-wrap: anywhere; }'),
        'long scope and meta values must wrap instead of overflowing');
    // 产品已确认不做独立筛选抽屉：竖排表单结构必须保留。
    assert(auditCss.includes('.security-audit-filter-grid { grid-template-columns: minmax(0, 1fr); }'),
        'audit filters must stay a single-column form on narrow screens');
    assert(!auditCss.includes('filter-drawer'),
        'the product decision is to keep the vertical filter form, not add a drawer');
}

// Syntax-check every maintained application script; skip vendored/minified bundles.
for (const file of fs.readdirSync(path.join(webRoot, 'js'))) {
    if (!/^app-.*\.js$/.test(file)) continue;
    const result = childProcess.spawnSync(process.execPath, ['--check', path.join(webRoot, 'js', file)], {
        encoding: 'utf8'
    });
    assert.strictEqual(result.status, 0, `${file} has a syntax error:\n${result.stderr}`);
}

console.log('ALL PASS: web asset loading, attachment metadata, 413 handling, cancellation, auth and JS syntax');
