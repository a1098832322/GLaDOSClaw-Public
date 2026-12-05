// GLaDOS Web Console - Page-level first-visit tips (页面级首次指引).
// Complements the task-driven guide in app-guide-tour.js: each configured page
// shows one lightweight card the first time the user enters it. Like the task
// guide, it only points at existing controls — it never submits a form or
// performs any action on the user's behalf.
(function () {
    const VERSION = '2026-09-22.v1';
    const STORAGE_KEY = 'glados_page_guide_v1';

    // 已被任务流覆盖的 models / model-management / chat / security-audit 不重复
    // 配置；guide 页语义自明。environments 保留条目供「?」手动打开，但不自动弹。
    const pageGuides = [
        {
            page: 'channels',
            overview: '配置与管理消息通道（Telegram / Discord / QQ 等），控制 AI 助手与外部平台的连接。',
            items: [
                { label: '通道卡片区', selector: '#page-channels #channelsGrid', desc: '查看已配置通道的名称、插件与启用状态。' },
                { label: '通道卡片操作', selector: '#page-channels .card[data-channel] .channel-card-actions', desc: '对单个通道执行配置、配对管理等操作。' },
                { label: '通道状态徽标', selector: '#page-channels .card[data-channel] .badge', desc: '查看通道当前处于已启用还是已禁用状态。' }
            ]
        },
        {
            page: 'sessions',
            overview: '查看历史会话列表，按用户 / 通道筛选，可恢复或清理对话上下文。',
            items: [
                { label: '筛选条件', selector: '#page-sessions #filterUserId, #page-sessions #filterChannel', desc: '按用户或通道筛选会话列表。' },
                { label: '全选会话', selector: '#page-sessions #selectAllSessions', desc: '全选当前页会话，配合批量操作使用。' },
                { label: '批量删除', selector: '#page-sessions #batchActions', alt: '#page-sessions #selectAllSessions', desc: '选中会话后出现在表格上方，删除选中的会话并显示选中数量。' },
                { label: '分页浏览', selector: '#page-sessions #prevPage', desc: '翻页浏览会话，可调整每页条数。' }
            ]
        },
        {
            page: 'cron',
            overview: '创建与管理定时任务，让 AI 在指定时间自动执行。',
            items: [
                { label: '新建定时任务', selector: '#page-cron #addCronBtn', desc: '创建一个新的定时任务。' },
                { label: '刷新任务列表', selector: '#page-cron #refreshCronBtn', desc: '重新加载最新的定时任务列表。' },
                { label: '任务列表', selector: '#page-cron #cronList', desc: '查看任务详情、编辑或启停任务。' }
            ]
        },
        {
            page: 'workspace',
            overview: '浏览与编辑 AI 工作目录（沙箱内）中的文件，查看并维护项目文件。',
            items: [
                { label: '复制路径', selector: '#page-workspace #workspacePathCopyBtn', desc: '复制 AI 工作空间的路径。' },
                { label: '刷新文件列表', selector: '#page-workspace #refreshFilesBtn', desc: '重新加载工作目录中的文件。' },
                { label: '文件列表', selector: '#page-workspace #workspaceFiles', desc: '在目录与文件之间切换，选择要查看或编辑的文件。' },
                { label: '保存文件', selector: '#page-workspace #saveFileBtn', alt: '#page-workspace #workspaceBreadcrumb', desc: '打开文件后保存当前编辑，保存状态显示在编辑器标题旁。' }
            ]
        },
        {
            page: 'skills',
            overview: '管理已安装的技能（Skills）：按名称搜索、查看技能列表与状态。新技能的查找与安装在「技能市场」页完成。',
            items: [
                { label: '搜索技能', selector: '#page-skills #skillsSearchInput', desc: '按名称搜索已安装的技能。' },
                { label: '技能卡片区', selector: '#page-skills #skillsGrid', desc: '查看技能的描述与版本信息。' },
                { label: '翻页浏览', selector: '#page-skills #prevSkillsPage', desc: '翻页浏览技能列表，可调整每页条数。' }
            ]
        },
        {
            page: 'skill-marketplace',
            overview: '从技能市场搜索并安装社区技能。',
            items: [
                { label: '搜索', selector: '#page-skill-marketplace #marketplaceSearchToggle', desc: '展开 / 收起搜索框，按名称、描述或作者搜索市场技能。' },
                { label: '清空搜索', selector: '#page-skill-marketplace #skillSearchClearBtn', desc: '清空当前搜索条件。' },
                { label: '刷新市场', selector: '#page-skill-marketplace #refreshMarketplaceBtn', desc: '重新加载技能市场列表。' },
                { label: '安装技能', selector: '#page-skill-marketplace #skillMarketGrid .btn-install', desc: '在技能卡片上安装选中的技能。' }
            ]
        },
        {
            page: 'mcp',
            overview: '配置外部工具（MCP 服务器），让 AI 能调用外部系统的能力。',
            items: [
                { label: 'MCP 总开关', selector: '#page-mcp #mcpEnabledToggleLabel', desc: '启用或停用外部工具（MCP）能力。' },
                { label: '添加服务器', selector: '#page-mcp #addMcpServerBtn', desc: '添加一个新的 MCP 服务器连接。' },
                { label: '服务器卡片区', selector: '#page-mcp #mcpServersGrid', desc: '查看、编辑服务器配置与其提供的工具。' }
            ]
        },
        {
            page: 'environments',
            overview: '集中配置运行参数、功能开关、Harness 框架、安全策略、市场与外部服务。',
            items: [
                { label: '保存配置', selector: '#page-environments #saveAgentConfigBtn', desc: '保存当前环境的修改。' },
                { label: '检查运行环境', selector: '#page-environments #checkRuntimeBtn', alt: '#page-environments #environment-tab-node', desc: '检查运行环境是否就绪（运行环境配置面板）。' },
                { label: '命令规则', selector: '#page-environments #addCommandRuleBtn', alt: '#page-environments #environment-tab-security', desc: '配置并测试需审批的命令规则（安全配置面板）。' },
                { label: '测试审计 AI', selector: '#page-environments #testAuditAiBtn', alt: '#page-environments #environment-tab-security', desc: '验证审计 AI 是否可用（安全配置面板）。' },
                { label: '市场选择', selector: '#page-environments #cfgMarketSelection', alt: '#page-environments #environment-tab-marketplace', desc: '选择技能 / 插件市场来源（市场选择面板）。' },
                { label: '操作指引设置', selector: '#page-environments label.toggle-label:has(> #guideSettingToggle)', alt: '#page-environments #environment-tab-interface', desc: '开启 / 关闭操作指引，或重置指引进度（操作指引面板）。' }
            ]
        },
        {
            page: 'token-usage',
            overview: '查看 Token 消耗统计，按模型 / 日期维度分析用量。',
            items: [
                { label: '刷新', selector: '#page-token-usage #tokenRefreshBtn', desc: '刷新用量统计数据。' },
                { label: '按模型统计', selector: '#page-token-usage #tokenByModelBody', desc: '查看各模型的 Token 消耗分布。' },
                { label: '按日期统计', selector: '#page-token-usage #tokenByDateBody', desc: '查看按日期的消耗趋势。' }
            ]
        },
        {
            page: 'dreams',
            overview: 'AI 会回顾主对话、整理重要信息，并在之后的交流中记住它们。',
            items: [
                { label: '概览', selector: '#page-dreams #dreamsTabOverview', desc: '已保存的长期记忆、梦境是否正常、自动整理预览了什么、以及真正需要你决策的事项。' },
                { label: '活动与决策', selector: '#page-dreams #dreamsTabActivity', desc: '活动记录是只读回顾（对话日记与运行记录）；需要你决策只列出确实要你判断的事项。' },
                { label: '整理今天', selector: '#page-dreams #dreamsGenerateDiaryBtn', alt: '#page-dreams #dreamsTabActivity', desc: '在「活动与决策 → 活动记录」里立刻回顾截至当前的主对话（不会自动写入长期记忆）。' },
                { label: '记忆库', selector: '#page-dreams #dreamsTabLibrary', desc: '短期观察、长期记忆与已归档；支持搜索、排序与翻页，可记住这条、修改、忽略、改回短期观察或恢复。' },
                { label: '设置', selector: '#page-dreams #dreamsTabSettings', desc: '启用/停用、整理时间与时区、自动化档位、三个阶段在做什么、运行记录与高级参数。' },
                // 这两项在「设置」视图内：主目标只在该视图可见，回退到对应的标签页
                // 保证指引项在任何视图下都能高亮到一个真实可见的入口。
                { label: '打开 DREAMS.md', selector: '#page-dreams #dreamsOpenFileBtn', alt: '#page-dreams #dreamsTabSettings', desc: '在「设置」里，跳转到工作空间并选中梦境日记文件，用同一个编辑器查看和编辑。' },
                { label: '回填 / 重置 / 清理', selector: '#page-dreams #dreamsBackfillBtn', alt: '#page-dreams #dreamsTabSettings', desc: '在「设置 → 高级维护」折叠区内，展开后可对已固化记忆执行回填、重置或清理。' }
            ]
        },
        {
            page: 'collaboration',
            overview: '发起与管理多智能体协作任务（跨 agent 分工）。',
            items: [
                { label: '新建协作任务', selector: '#page-collaboration #newCollabBtn', desc: '发起一个跨智能体分工的协作任务。' },
                { label: '刷新协作列表', selector: '#page-collaboration #refreshCollabBtn', desc: '重新加载协作任务列表。' },
                { label: '任务列表', selector: '#page-collaboration #collabTableBody', desc: '查看任务进度与成员分工。' }
            ]
        },
        {
            page: 'agents',
            overview: '管理专家团：创建与管理可复用的专家身份，配置预置 Prompt、模型与工具。',
            items: [
                { label: '新建专家', selector: '#page-agents #createAgentBtn', desc: '创建一个新的专家并配置身份 Prompt、模型与工具。' },
                { label: '搜索专家', selector: '#page-agents #agentsSearchInput', desc: '按名称或简介搜索专家。' },
                { label: '专家卡片区', selector: '#page-agents #agentsGrid', desc: '查看或编辑专家配置，可从这里进入与专家的主对话。' },
                { label: '翻页浏览', selector: '#page-agents #prevAgentsPage', desc: '翻页浏览专家列表。' }
            ]
        },
        {
            page: 'teams',
            overview: '创建与管理协作团队，进行多角色群聊与任务协同。',
            items: [
                { label: '创建团队', selector: '#page-teams #createTeamBtn', desc: '新建一个多角色协作团队。' },
                { label: '团队列表', selector: '#page-teams #teamList', desc: '选择要进入的团队。' },
                { label: '群成员面板', selector: '#page-teams #teamMembersBtn', alt: '#page-teams #teamList', desc: '进入团队后查看成员与分工。' },
                { label: '任务看板', selector: '#page-teams #teamTasksBtn', alt: '#page-teams #teamList', desc: '进入团队后查看任务与进度。' },
                { label: '运行控制', selector: '#page-teams #teamPauseBtn', alt: '#page-teams #teamList', desc: '进入团队后可暂停、恢复或取消团队运行。' }
            ]
        },
        {
            page: 'team-deployment',
            overview: '配置团队部署：部署开关、默认角色、共同作者域、成员管理与角色权限分配。',
            items: [
                { label: '部署总开关', selector: '#page-team-deployment #teamDeploymentEnabled', desc: '开启或关闭团队部署能力。' },
                { label: '默认策略', selector: '#page-team-deployment #teamDefaultRole', desc: '设置默认角色、共同作者域与提供商回退策略。' },
                { label: '成员管理', selector: '#page-team-deployment #teamAddUser', desc: '添加成员并分配角色。' },
                { label: '角色权限', selector: '#page-team-deployment #teamAddRole', desc: '添加角色并配置权限。' },
                { label: '保存设置', selector: '#page-team-deployment #teamDeploymentSave', desc: '保存部署设置。' }
            ]
        },
        {
            page: 'update',
            overview: '检查并安装 GLaDOSClaw 新版本。',
            items: [
                { label: '检查更新', selector: '#page-update #checkUpdateBtn', desc: '检查是否有可用的新版本。' },
                { label: '下载更新包', selector: '#page-update #downloadUpdateBtn', alt: '#page-update #updateStatusBadge', desc: '检测到可用更新后出现，下载新版本的更新包。' },
                { label: '应用更新', selector: '#page-update #applyUpdateBtn', alt: '#page-update #updateStatusBadge', desc: '更新包下载完成后出现，安装更新并重启。' }
            ]
        },
        {
            page: 'evolution-review',
            overview: '审核 AI 的进化提案（自我改进建议与提示词变体），决定采纳或驳回。',
            items: [
                { label: '提案列表', selector: '#page-evolution-review #proposalsTableBody', desc: '查看待审核的进化提案并做出采纳或驳回决策。' },
                { label: '健康报告', selector: '#page-evolution-review #healthTableBody', desc: '查看自我改进的健康度报告。' },
                { label: '提示词变体', selector: '#page-evolution-review #promptVariantsBody', desc: '查看提示词变体的审核记录。' },
                { label: '复制详情', selector: '#page-evolution-review #promptDetailCopyBtn', alt: '#page-evolution-review #evolution-prompt-section', desc: '在详情弹窗（点击变体行的「查看」）中复制 Prompt 原文。' }
            ]
        },
        {
            page: 'plugins',
            overview: '管理本地插件与 ClawHub 插件市场安装（启用 / 停用 / 扫描）。',
            items: [
                { label: '扫描本地插件', selector: '#page-plugins #scanPluginsBtn', desc: '扫描本地插件目录并更新统计。' },
                { label: '本地插件表', selector: '#page-plugins #pluginsTableBody', desc: '查看、启用或停用本地插件。' },
                { label: '搜索插件市场', selector: '#page-plugins #clawHubPluginSearch', desc: '在插件市场中搜索插件。' },
                { label: '刷新市场', selector: '#page-plugins #refreshClawHubPluginsBtn', desc: '重新加载插件市场列表。' },
                { label: '市场插件表', selector: '#page-plugins #clawHubPluginsTableBody', desc: '查看并安装市场插件。' }
            ]
        },
        {
            page: 'feedback',
            overview: '提交产品反馈（标题 / 内容 / 版本 / 是否公开），查看我的反馈与公开反馈。',
            items: [
                { label: '反馈标题 / 内容', selector: '#page-feedback #fbTitle', desc: '填写反馈的标题与详细内容。' },
                { label: '版本与反馈人', selector: '#page-feedback #fbVersion', desc: '填写版本号与反馈人信息。' },
                { label: '是否公开', selector: '#page-feedback label.toggle-label:has(> #fbPublic)', desc: '选择反馈是否公开显示。' },
                { label: '提交反馈', selector: '#page-feedback #fbSubmitBtn', desc: '提交当前填写的反馈。' },
                { label: '反馈列表', selector: '#page-feedback #fbMyList', desc: '查看我的反馈与公开反馈。' }
            ]
        }
    ];

    const identityKey = () => {
        const username = String(window.app?.currentUsername || 'owner').trim() || 'owner';
        return username.replace(/[^A-Za-z0-9._-]/g, '_').slice(0, 80);
    };

    const readAll = () => {
        try {
            const parsed = JSON.parse(localStorage.getItem(STORAGE_KEY) || '{}');
            return parsed && typeof parsed === 'object' ? parsed : {};
        } catch (_) {
            return {};
        }
    };

    const readEntry = () => {
        const value = readAll()[identityKey()];
        if (!value || typeof value !== 'object') return { version: VERSION, seen: {} };
        return {
            version: VERSION,
            seen: value.seen && typeof value.seen === 'object' ? value.seen : {}
        };
    };

    const writeEntry = (entry) => {
        try {
            const all = readAll();
            all[identityKey()] = entry;
            localStorage.setItem(STORAGE_KEY, JSON.stringify(all));
            return true;
        } catch (_) {
            return false;
        }
    };

    const setHidden = (element, hidden) => { if (element) element.hidden = hidden; };
    // 目标被 overflow 容器折叠或滚出视野时，逐层求交集得到可见矩形，
    // 与任务流聚光灯（app-guide-tour.js）保持同一行为。
    const getVisibleRect = (target) => {
        let rect = target.getBoundingClientRect();
        let node = target.parentElement;
        while (node && node !== document.documentElement) {
            const style = getComputedStyle(node);
            if (/(auto|scroll|hidden|clip)/.test(style.overflow + style.overflowX + style.overflowY)) {
                const box = node.getBoundingClientRect();
                const left = Math.max(rect.left, box.left);
                const top = Math.max(rect.top, box.top);
                const right = Math.min(rect.right, box.right);
                const bottom = Math.min(rect.bottom, box.bottom);
                rect = { left, top, right, bottom, width: right - left, height: bottom - top };
                if (rect.width <= 4 || rect.height <= 4) return null;
            }
            node = node.parentElement;
        }
        const left = Math.max(rect.left, 0);
        const top = Math.max(rect.top, 0);
        const right = Math.min(rect.right, window.innerWidth);
        const bottom = Math.min(rect.bottom, window.innerHeight);
        if (right - left <= 4 || bottom - top <= 4) return null;
        return { left, top, right, bottom, width: right - left, height: bottom - top };
    };

    GLaDOSConsole.prototype.initPageGuide = function () {
        if (this._pageGuideInitialized) return;
        const container = document.getElementById('pageGuide');
        const card = document.getElementById('pageGuideCard');
        if (!container || !card) return;
        this._pageGuideInitialized = true;
        this._pageGuideReady = true;

        const overlay = document.getElementById('pageGuideOverlay');
        const spotlight = document.getElementById('pageGuideSpotlight');
        const title = document.getElementById('pageGuideTitle');
        const overview = document.getElementById('pageGuideOverview');
        const items = document.getElementById('pageGuideItems');
        const dragHandle = document.getElementById('pageGuideDragHandle');
        const okBtn = document.getElementById('pageGuideOkBtn');
        const replayBtn = document.getElementById('pageGuideReplayBtn');
        let currentGuide = null;
        let activeItem = null;
        let lastFocus = null;
        let spotlightPositioned = false;
        let revealing = false;

        const isGuideEnabled = () => !this._embeddedGuideState || this._embeddedGuideState.enabled !== false;
        const taskFlowVisible = () => {
            const root = document.getElementById('embeddedGuide');
            return Boolean(root && !root.hidden);
        };
        // §3.3 的互斥定义：任务流已开始且未被关闭即算“引导中”，与卡片当前
        // 是否可见无关（「稍后」/Esc 只是暂时隐藏步骤卡）。
        const taskFlowInProgress = () => {
            const state = this._embeddedGuideState;
            return Boolean(state && state.started && !state.dismissed);
        };
        const hasSeen = (page) => Boolean(readEntry().seen[page]);
        const markSeen = (page) => {
            const entry = readEntry();
            if (entry.seen[page]) return;
            entry.seen[page] = true;
            writeEntry(entry);
        };

        const clearSpotlight = () => {
            setHidden(overlay, true);
            spotlightPositioned = false;
            activeItem = null;
        };

        // 说明项的主目标可能处于隐藏/条件未满足状态（隐藏 checkbox、需先
        // 选中/打开某控件）。此时回退到同一页面始终可见的入口/容器，
        // 保证「悬停说明项必有可见控件被高亮」；不向 display:none 画聚光灯。
        const resolveVisibleTarget = (selector, fallback) => {
            for (const sel of [selector, fallback]) {
                if (!sel) continue;
                const target = document.querySelector(sel);
                if (target && getVisibleRect(target)) return target;
            }
            return null;
        };

        const spotlightItem = (selector, fallback) => {
            activeItem = { selector: selector || null, fallback: fallback || null };
            let target = resolveVisibleTarget(activeItem.selector, activeItem.fallback);
            if (!target) {
                // 目标存在但滚出视口（长页面下方的控件）：与任务流同款，
                // 滚到视野中央后再聚光，而不是让聚光灯落在空白处或干脆不显示。
                const existing = [activeItem.selector, activeItem.fallback]
                    .map(sel => sel ? document.querySelector(sel) : null)
                    .find(el => el && el.getClientRects().length > 0);
                if (existing && !revealing) {
                    revealing = true;
                    existing.scrollIntoView({ block: 'center', inline: 'nearest' });
                    window.requestAnimationFrame(() => {
                        revealing = false;
                        spotlightItem(activeItem.selector, activeItem.fallback);
                    });
                    return;
                }
                setHidden(overlay, true);
                return;
            }
            const rect = getVisibleRect(target);
            if (!rect) { setHidden(overlay, true); return; }
            // 页面进入动画会持续改变目标的 rect（与任务流同款防御）：
            // 等动画结束再显示聚光灯，避免它追着动画中的旧位置跑。
            // 无限循环的动画（如加载指示）不算“移动中”，否则聚光灯永远无法出现。
            const activePage = target.closest('.page.active');
            const pageIsMoving = activePage?.getAnimations?.().some(animation => {
                if (animation.playState !== 'running') return false;
                const timing = animation.effect?.getComputedTiming?.();
                return !timing || timing.iterations !== Infinity;
            }) ?? false;
            if (pageIsMoving) {
                setHidden(overlay, true);
                window.requestAnimationFrame(() => spotlightItem(activeItem.selector, activeItem.fallback));
                return;
            }
            const pad = 6;
            // 目标可能刚被异步渲染重排：首次定位立即贴合，滚动时保持平滑过渡。
            const needsImmediatePosition = !spotlightPositioned;
            if (needsImmediatePosition) spotlight.style.setProperty('transition', 'none');
            spotlight.style.top = `${Math.max(rect.top - pad, 4)}px`;
            spotlight.style.left = `${Math.max(rect.left - pad, 4)}px`;
            spotlight.style.width = `${rect.width + pad * 2}px`;
            spotlight.style.height = `${rect.height + pad * 2}px`;
            setHidden(overlay, false);
            if (needsImmediatePosition) {
                void spotlight.offsetWidth;
                spotlightPositioned = true;
                window.requestAnimationFrame(() => {
                    if (spotlightPositioned) spotlight.style.removeProperty('transition');
                });
            }
        };

        const renderItems = (guide) => {
            items.replaceChildren(...guide.items.map(item => {
                const li = document.createElement('li');
                li.className = 'page-guide-item';
                li.dataset.selector = item.selector;
                if (item.alt) li.dataset.fallback = item.alt;
                li.tabIndex = 0;
                const label = document.createElement('span');
                label.className = 'page-guide-item-label';
                label.textContent = item.label;
                const desc = document.createElement('span');
                desc.className = 'page-guide-item-desc';
                desc.textContent = `—— ${item.desc}`;
                li.append(label, desc);
                return li;
            }));
        };

        const showCard = (guide, { focusFirst = false } = {}) => {
            // 与任务流互斥：任务流卡片可见时不叠加页面级提示。
            if (taskFlowVisible()) return false;
            if (container.hidden) lastFocus = document.activeElement;
            currentGuide = guide;
            container.dataset.guidePage = this.currentPage || '';
            title.textContent = `${this.getPageTitle(guide.page)} · 页面指引`;
            overview.textContent = guide.overview;
            renderItems(guide);
            setHidden(container, false);
            setHidden(card, false);
            clearSpotlight();
            if (focusFirst) {
                window.setTimeout(() => items.querySelector('.page-guide-item')?.focus(), 0);
            } else {
                window.setTimeout(() => okBtn?.focus(), 0);
            }
            return true;
        };

        const hideCard = (markSeenOnClose, restoreFocus = true) => {
            if (container.hidden) return;
            if (markSeenOnClose && currentGuide) markSeen(currentGuide.page);
            currentGuide = null;
            clearSpotlight();
            setHidden(card, true);
            setHidden(container, true);
            // 不记忆位置：关闭即恢复默认右上角。
            ['left', 'top', 'right'].forEach(prop => card.style.removeProperty(prop));
            if (restoreFocus && lastFocus?.isConnected) {
                window.setTimeout(() => lastFocus?.focus(), 0);
            }
            lastFocus = null;
        };

        items.addEventListener('mouseover', event => {
            const item = event.target.closest('.page-guide-item');
            if (item) spotlightItem(item.dataset.selector, item.dataset.fallback);
        });
        // 悬停与键盘聚焦都指向同一聚光灯，保证可访问性路径一致。
        items.addEventListener('focusin', event => {
            const item = event.target.closest('.page-guide-item');
            if (item) spotlightItem(item.dataset.selector, item.dataset.fallback);
        });
        items.addEventListener('click', event => {
            const item = event.target.closest('.page-guide-item');
            if (item) spotlightItem(item.dataset.selector, item.dataset.fallback);
        });

        okBtn?.addEventListener('click', () => hideCard(true));
        document.getElementById('pageGuideClose')?.addEventListener('click', () => hideCard(true));
        replayBtn?.addEventListener('click', () => {
            items.querySelector('.page-guide-item')?.focus();
        });

        document.addEventListener('keydown', event => {
            if (event.key !== 'Escape' || container.hidden) return;
            event.preventDefault();
            hideCard(true);
        });

        // 页面滚动时聚光灯贴住当前说明项（capture 覆盖内部滚动容器）。
        const repositionSpotlight = () => {
            if (container.hidden || !activeItem) return;
            spotlightItem(activeItem.selector, activeItem.fallback);
        };
        window.addEventListener('scroll', repositionSpotlight, true);
        window.addEventListener('resize', repositionSpotlight);
        // 异步列表渲染会让目标在同帧内重排：与任务流一致，用 MutationObserver
        // 让聚光灯在 DOM 变化后重新贴合当前说明项。
        const pageContainer = document.getElementById('dynamic-pages-container');
        if (pageContainer && window.MutationObserver) {
            new MutationObserver(repositionSpotlight).observe(pageContainer, { childList: true, subtree: true });
        }

        // 按住标题栏可临时挪开卡片（不记忆位置）；触屏不启用拖拽，
        // 位移小于 6px 视为点击，避免与关闭按钮的点击语义混淆。
        let drag = null;
        dragHandle?.addEventListener('pointerdown', event => {
            if (event.pointerType === 'touch') return;
            if (event.target.closest('button')) return;
            const rect = card.getBoundingClientRect();
            drag = {
                pointerId: event.pointerId,
                startX: event.clientX,
                startY: event.clientY,
                originLeft: rect.left,
                originTop: rect.top,
                width: rect.width,
                height: rect.height,
                moved: false
            };
            dragHandle.setPointerCapture(event.pointerId);
        });
        dragHandle?.addEventListener('pointermove', event => {
            if (!drag || event.pointerId !== drag.pointerId) return;
            const dx = event.clientX - drag.startX;
            const dy = event.clientY - drag.startY;
            if (!drag.moved && Math.hypot(dx, dy) < 6) return;
            drag.moved = true;
            card.classList.add('is-dragging');
            const margin = 8;
            const left = Math.min(Math.max(drag.originLeft + dx, margin), Math.max(window.innerWidth - drag.width - margin, margin));
            const top = Math.min(Math.max(drag.originTop + dy, margin), Math.max(window.innerHeight - drag.height - margin, margin));
            card.style.left = `${left}px`;
            card.style.top = `${top}px`;
            card.style.right = 'auto';
        });
        const endDrag = (event) => {
            if (!drag || event.pointerId !== drag.pointerId) return;
            drag = null;
            card.classList.remove('is-dragging');
        };
        dragHandle?.addEventListener('pointerup', endDrag);
        dragHandle?.addEventListener('pointercancel', endDrag);

        this.refreshPageGuide = (page) => {
            if (!this._pageGuideReady) return;
            // 每次页面切换先收起：卡片属于单页，位置不跨页保留。
            hideCard(false, false);
            const guide = pageGuides.find(entry => entry.page === page);
            if (!guide) return;
            // 环境配置是持续编辑页：自动弹会遮挡正在编辑的字段，仅保留「?」手动打开。
            if (page === 'environments') return;
            if (!isGuideEnabled()) return;
            if (hasSeen(page)) return;
            // 任务流引导中（started 且未 dismiss，含卡片被「稍后」暂时隐藏）
            // 时不自动弹，符合 §3.3 的互斥定义；任务流完成或关闭后恢复。
            if (taskFlowVisible() || taskFlowInProgress()) return;
            showCard(guide);
        };

        this.hidePageGuide = (restoreFocus = false) => hideCard(false, restoreFocus);

        this.resetPageGuide = () => {
            try {
                const all = readAll();
                delete all[identityKey()];
                localStorage.setItem(STORAGE_KEY, JSON.stringify(all));
            } catch (_) { /* localStorage 不可用时不影响业务 */ }
        };

        // 页头「?」入口的重播路径：当前页配置了页面级提示且任务流未在展示时接管。
        this.replayPageGuide = () => {
            if (!this._pageGuideReady) return false;
            const guide = pageGuides.find(entry => entry.page === this.currentPage);
            if (!guide) return false;
            if (taskFlowVisible()) return false;
            return showCard(guide, { focusFirst: true });
        };

        this.refreshPageGuide(this.currentPage);
    };
})();
