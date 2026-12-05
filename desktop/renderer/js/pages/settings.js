// 设置首页按用户任务组织；原子页面和 tab 深链接保持不变。
(function () {
    const Desk = window.Desk;
    const { h } = Desk.ui;
    const sections = new Map();
    const groups = [
        { id: 'ai', title: '模型与服务', task: '管理模型与服务', desc: '配置模型、网络代理、联网工具和对话压缩。', icon: 'cpu', items: ['model', 'compression', 'network'] },
        { id: 'preferences', title: '外观与桌宠', task: '调整使用体验', desc: '主题、窗口、通知、快捷键和桌宠。', icon: 'sun', items: ['appearance', 'shortcuts', 'pet'] },
        { id: 'security', title: '安全与账号', task: '管理安全与账号', desc: '管理登录账号、密码、操作授权和成员。', icon: 'shield', items: ['security', 'members'] },
        { id: 'connections', title: '消息通道', task: '连接消息平台', desc: '配置由插件提供的外部消息通道。', icon: 'globe', items: ['channel'] },
        { id: 'data', title: '数据与用量', task: '管理数据与用量', desc: '查看用量、管理记忆和迁移配置。', icon: 'list', items: ['token', 'memory', 'share'] },
        { id: 'advanced', title: '运行与高级', task: '配置运行环境', desc: '命令执行、后台功能和协作设置。', icon: 'terminal', items: ['environment'] },
        { id: 'help', title: '关于与帮助', task: '获取帮助', desc: '查看版本、用户手册和日志。', icon: 'info', items: ['about'] },
    ];
    const searchItems = [
        { id: 'model', terms: '模型与对话 模型 AI 服务 提供商 供应商 API Key 密钥 图片 视频 思考 自动路由', desc: '连接服务商，管理模型及默认模型。' },
        { id: 'appearance', terms: '外观 主题 亮色 暗色 窗口 通知', desc: '调整主题、窗口和通知。' },
        { id: 'shortcuts', terms: '快捷键 热键 唤起窗口', desc: '查看和配置快捷键。' },
        { id: 'compression', terms: '模型与对话 对话压缩 上下文 长对话 Token', desc: '管理长对话和压缩。' },
        { id: 'pet', terms: '桌宠 宠物 widget 皮肤 动作 DLC 动画', desc: '管理桌宠窗口、组件、皮肤和动作。' },
        { id: 'security', terms: '安全 授权 审批 密码 账号 审计 文件 权限', desc: '管理密码、审批和安全策略。' },
        { id: 'members', terms: '成员 用户 团队 角色 权限', desc: '管理团队成员及角色。' },
        { id: 'network', terms: '模型与服务 网络 代理 联网 搜索 抓取', desc: '配置代理和联网工具。' },
        { id: 'channel', terms: '消息通道 通道 渠道 消息 平台 插件', desc: '配置插件提供的消息通道。' },
        { id: 'token', terms: 'Token 用量 费用 成本 账单', desc: '查看用量及预计费用。' },
        { id: 'memory', terms: '记忆 学习 梦境 数据', desc: '查看和管理记忆。' },
        { id: 'share', terms: '配置 导入 导出 迁移 备份', desc: '加密迁移配置。' },
        { id: 'environment', terms: '运行环境 命令 超时 Node Python WSL Harness 协作 市场', desc: '调整运行环境及高级参数。' },
        { id: 'about', terms: '帮助 更新 版本 手册 指引 日志 反馈', desc: '获取帮助、查看版本和日志。' },
    ];
    // Search targets describe stable page labels, rather than mounting settings pages in the background.
    const searchTargets = [
        ['model', '模型与对话', '模型 服务商 对话'],
        ['model', '默认模型', '主模型 对话模型'], ['model', '识图模型', '图片 视觉'], ['model', '子代理模型', '子智能体'],
        ['model', '最大输出 Token', '单次输出长度 模型限制'],
        ['model', '启用自动路由', '故障切换 备用模型'], ['model', '主模型思考', '推理 思考强度'],
        ['compression', '对话压缩', '上下文 历史 压缩 长对话'],
        ...['自动压缩对话', '团队省 Token 模式', '对话压缩强度', '压缩后保留消息数', 'Token 占比阈值（%）'].map((title) => ['compression', title, '']),
        ['appearance', '主题', '亮色 暗色 跟随系统'], ['appearance', '系统通知', '消息提醒'],
        ...['开机自启', '关闭窗口时最小化到托盘', '默认工作空间', '审批请求', 'AI 提问', '任务完成', '对话回复完成'].map((title) => ['appearance', title, '']),
        ['shortcuts', '快捷键', '热键 快捷方式'],
        ['pet', '显示桌宠', '启用 开启 宠物'], ['pet', '导入引擎', '安装引擎'], ['pet', '导入皮肤', '安装皮肤 换装'],
        ['pet', '导入动作包', '安装动作 动画'], ['pet', '桌宠缩放', '大小'], ['pet', '回复气泡', '消息 气泡'],
        ['pet', '渲染引擎', '引擎 组件'], ['pet', '皮肤包', '皮肤 组件'], ['pet', '动作包', '动作 动画 组件'],
        ['pet', '减少动态效果', '动画'],
        ['security', '账号与密码', '账号 用户名 显示名 密码 修改密码 修改账号', { focus: 'password' }],
        ['security', '恢复码', '恢复码 生成 轮换 一次性', { focus: 'recovery' }],
        ['security', '重置密码', '恢复码 忘记密码 密码找回', { focus: 'reset' }],
        ['security', '审批模式', '授权 审批'],
        ['security', '安全策略', '文件 权限'], ['security', '高级：命令规则、导出与回滚', '命令 规则'],
        ['security', '待处理审批', '授权 请求', { focus: 'pending' }], ['security', '安全审计记录', '审计 日志', { focus: 'audit' }],
        ['members', '成员与权限', '团队 用户 角色'],
        ['network', '代理', '网络 HTTP SOCKS'], ['network', '联网搜索', '搜索提供方 Brave', { focus: 'web-tools' }],
        ['network', '网页抓取', '抓取提供方', { focus: 'web-tools' }], ['channel', '通道', '消息 平台 插件'],
        ['token', 'Token 用量', '费用 成本 账单'], ['memory', 'Dreams 自动应用', '记忆 学习'],
        ['memory', '它记住了什么', '记忆'], ['memory', '最近的学习', '成长'],
        ['share', '加密导出', '配置 备份 迁移'], ['share', '导入配置', '配置 迁移'],
        ['environment', 'AI 回复与执行参数', '模型 参数 超时 工具'], ['environment', 'AI 主动检查', '主动检查 巡视 待办 潜在问题'],
        ['environment', '自动进化与反思', '反馈 Prompt 反思 进化'],
        ['environment', '高级协作设置（Harness）', '多智能体 团队'], ['environment', '技能市场与外部服务', '市场 地址'],
        ['environment', '运行时与命令执行', 'Node Python WSL shell'],
        ...['温度参数', '最大工具迭代次数', 'LLM 读取超时（秒）', '命令执行超时（秒）', 'Hook 脚本超时（秒）', '插件桥接超时（秒）', '子代理最长执行时间（分钟）', '生图成本自动放行阈值（元）', '视频成本自动放行阈值（元）', '改图上下文保留张数', '启用主动检查', '主动检查间隔（分钟）', '反馈收集', 'Prompt 优化', '工具反思', '进化周期（小时）', '启用 Harness', '自动选型路由', '自动路由最低置信度', '协同模式', '微内核 Worker 池', '团队 Token 预算', '团队资源冲突策略', '市场来源', '自定义市场 URL', '反馈服务器地址', 'Node.js', 'Python', 'Windows 命令执行策略', 'WSL 发行版', 'WSL 工作目录策略'].map((title) => ['environment', title, '']),
        ['about', '版本与更新', '版本 更新 升级', { subtab: 'update' }],
        ['about', '更新服务器地址', '更新源 升级', { subtab: 'update' }],
        ['about', '程序启动时自动检查更新', '自动升级', { subtab: 'update' }],
        ['about', '日志', '日志 排障', { subtab: 'logs' }], ['about', '帮助与反馈', '手册 帮助 反馈', { subtab: 'help' }],
        ['about', '阅读用户手册', '使用指南', { subtab: 'help' }], ['about', '首次使用引导', '新手 教程', { subtab: 'help' }],
    ].map(([id, title, terms, params]) => ({ id, title, terms, params: params || {} }));
    let root = null, navEl = null, contentEl = null, searchEl = null;
    let activeId = 'home', activeFocus = '', activeParams = {}, cleanup = null, stopHighlight = null;

    function markedText(value, query) {
        const text = String(value || ''), index = text.toLowerCase().indexOf(query.toLowerCase());
        return index < 0 || !query ? [text] : [text.slice(0, index), h('mark.settings-match', text.slice(index, index + query.length)), text.slice(index + query.length)];
    }
    function searchMatches(query) {
        const q = query.trim().toLowerCase();
        if (!q) return [];
        const details = searchTargets.filter((item) => sections.has(item.id) && `${item.title} ${item.terms}`.toLowerCase().includes(q));
        const ids = new Set(details.map((item) => item.id));
        const pages = searchItems.filter((item) => sections.has(item.id) && !ids.has(item.id) && `${item.terms} ${sections.get(item.id).title} ${groupFor(item.id)?.title || ''}`.toLowerCase().includes(q))
            .map((item) => ({ ...item, title: sections.get(item.id).title, params: {} }));
        return [...details, ...pages];
    }

    const groupFor = (id) => groups.find((g) => g.items.includes(id));
    function renderNav() {
        if (!navEl) return;
        const query = searchEl?.value.trim() || '';
        const results = query ? searchMatches(query) : [];
        navEl.replaceChildren();
        navEl.appendChild(h('button.settings-group-item', { type: 'button', class: activeId === 'home' ? 'active' : '',
            'aria-current': activeId === 'home' ? 'page' : 'false', onclick: () => open('home') },
            h('span', { html: Desk.icon('list') }), h('span', '设置首页')));
        const activeGroup = activeId.startsWith('group-') ? activeId.slice(6) : groupFor(activeId)?.id;
        groups.forEach((group) => {
            const matching = results.filter((item) => group.items.includes(item.id));
            if (query && !matching.length) return;
            const expanded = query ? true : activeGroup === group.id;
            const groupActive = activeId === 'group-' + group.id;
            navEl.appendChild(h('button.settings-group-item', { type: 'button', dataset: { group: group.id },
                class: groupActive ? 'active' : expanded ? 'expanded' : '', 'aria-expanded': String(expanded), onclick: () => open('group-' + group.id) },
                h('span', { html: Desk.icon(group.icon) }), h('span', ...markedText(group.title, query))));
            const children = h('div.settings-nav-children', { hidden: !expanded });
            group.items.forEach((id) => {
                const s = sections.get(id);
                const found = matching.filter((item) => item.id === id);
                if (!s || (query && !found.length)) return;
                children.appendChild(h('button.settings-nav-item', { type: 'button', dataset: { section: id },
                    class: id === activeId ? 'active' : '', 'aria-current': id === activeId ? 'page' : 'false', onclick: () => open(id) }, s.title));
                if (query) found.forEach((item) => children.appendChild(h('button.settings-nav-match', {
                    type: 'button', onclick: () => open(item.id, item.params, item.title),
                }, ...markedText(item.title, query))));
            });
            navEl.appendChild(children);
        });
    }
    function card(group) {
        return h('button.settings-task', { type: 'button', dataset: { group: group.id }, onclick: () => open('group-' + group.id) },
            h('span.settings-task-icon', { html: Desk.icon(group.icon) }), h('strong', group.task), h('span.settings-task-desc', group.desc));
    }
    function renderHome(box) {
        box.append(h('div.settings-welcome', h('h2', '你想做什么？'), h('p.muted', '从要完成的事情开始。')),
            h('div.settings-task-grid', groups.map(card)));
    }
    function renderGroup(box, group) {
        box.append(h('div.set-head', h('h2', group.title), h('p.muted.small', group.desc)));
        const list = h('div.settings-links');
        group.items.forEach((id) => {
            const s = sections.get(id), info = searchItems.find((v) => v.id === id);
            if (!s) return;
            list.appendChild(h('button.settings-link', { type: 'button', dataset: { target: id }, onclick: () => open(id) },
                h('span.settings-link-icon', { html: Desk.icon(s.icon || group.icon) }),
                h('span.settings-link-text', h('strong', s.title), info ? h('span.muted.small', info.desc) : null),
                h('span.settings-link-arrow', { html: Desk.icon('chevron-right') })));
        });
        box.appendChild(list);
    }
    function renderSearch(query) {
        if (cleanup) { cleanup(); cleanup = null; }
        if (stopHighlight) { stopHighlight(); stopHighlight = null; }
        const box = h('div.settings-section');
        const normalized = query.trim().toLowerCase();
        const matches = searchMatches(query);
        renderNav();
        box.append(h('div.set-head', h('h2', '搜索设置'), h('p.muted.small', `“${query.trim()}”的搜索结果`)));
        const list = h('div.settings-links');
        matches.forEach((item) => {
            const s = sections.get(item.id), group = groupFor(item.id);
            const matchedTerm = item.terms?.split(/\s+/).find((term) => term.toLowerCase().includes(normalized));
            list.appendChild(h('button.settings-link', { type: 'button', dataset: { result: item.id }, onclick: () => open(item.id, item.params, item.title) },
                h('span.settings-link-icon', { html: Desk.icon(s.icon) }),
                h('span.settings-link-text', h('strong', ...markedText(item.title, normalized)),
                    h('span.muted.small', ...markedText(`${group.title} · ${s.title}`, normalized)),
                    matchedTerm && !item.title.toLowerCase().includes(normalized) ? h('span.muted.small', '匹配：', ...markedText(matchedTerm, normalized)) : null),
                h('span.settings-link-arrow', { html: Desk.icon('chevron-right') })));
        });
        box.appendChild(matches.length ? list : h('p.muted', '没有找到相关设置，请尝试其他关键词。'));
        contentEl.replaceChildren(box);
    }
    function highlightTarget(box, title) {
        let observer, timer;
        const stop = () => { if (observer) observer.disconnect(); if (timer) clearTimeout(timer); };
        const find = () => {
            const candidates = box.querySelectorAll('.set-row-title, .set-group-title > span, .field > label, summary, h2, h3, [role="tab"]');
            const label = [...candidates].find((element) => element.textContent.trim().toLowerCase() === title.toLowerCase());
            if (!label) return false;
            stop();
            let parent = label.parentElement;
            while (parent && parent !== box) { if (parent.tagName === 'DETAILS') parent.open = true; parent = parent.parentElement; }
            const target = label.closest('.set-row, .field, details, .sec-section, [role="tab"]') || label;
            target.classList.add('settings-search-target');
            target.scrollIntoView({ block: 'center', behavior: 'smooth' });
            return true;
        };
        if (!find()) {
            observer = new MutationObserver(find);
            observer.observe(box, { childList: true, subtree: true, characterData: true });
            timer = setTimeout(stop, 10000);
        }
        return stop;
    }
    function open(id, params, targetTitle) {
        if (id === 'web-tools') { id = 'network'; params = { ...(params || {}), focus: 'web-tools' }; }
        const group = id && id.startsWith('group-') ? groups.find((g) => 'group-' + g.id === id) : null;
        const s = sections.get(id);
        if (!contentEl) return;
        if (!s && !group) id = 'home';
        if (cleanup) { try { cleanup(); } catch (e) { console.error(e); } cleanup = null; }
        if (stopHighlight) { stopHighlight(); stopHighlight = null; }
        activeId = id;
        activeParams = params || {};
        activeFocus = (params && params.focus) || '';
        if (searchEl) searchEl.value = '';
        renderNav();
        const box = h('div.settings-section');
        contentEl.replaceChildren(box);
        contentEl.scrollTop = 0;
        try {
            if (id === 'home') renderHome(box);
            else if (group) renderGroup(box, group);
            else {
                const result = s.render(box, { params: params || {} });
                if (typeof result === 'function') cleanup = result;
                if (targetTitle) stopHighlight = highlightTarget(box, targetTitle);
            }
        } catch (err) { console.error('[settings] render', id, err); box.appendChild(Desk.ui.errorBox(`加载失败：${err.message}`)); }
        if (Desk.currentPage === 'settings') {
            const query = new URLSearchParams({ ...(params || {}), tab: id });
            const hash = '#/settings?' + query;
            if (location.hash !== hash) history.replaceState(null, '', hash);
        }
    }
    Desk.settings = { register(section) { sections.set(section.id, section); renderNav(); }, open, activeId: () => activeId };
    Desk.registerPage('settings', {
        mount(el) {
            root = el;
            navEl = h('nav.settings-nav', { 'aria-label': '设置分类' });
            searchEl = h('input.input.settings-search', { type: 'search', placeholder: '搜索设置', 'aria-label': '搜索设置',
                oninput: (e) => { const value = e.target.value; if (value.trim()) renderSearch(value); else open(activeId, activeParams); } });
            contentEl = h('div.settings-content');
            el.appendChild(h('div.page', h('div.page-header', h('h1', '设置')),
                h('div.settings-layout', h('div.settings-sidebar', searchEl, navEl), contentEl)));
            renderNav();
        },
        onShow(params) {
            const want = params?.tab || 'home';
            if (want !== activeId || params?.focus || params?.subtab || (params?.focus || '') !== activeFocus || searchEl.value.trim() || !contentEl.firstChild) open(want, params);
        },
    });
})();
