// Java 后端运行参数、技能市场和运行时设置；应用整体更新由 Desktop updater 管理。
(function () {
    const Desk = window.Desk;
    const { h, toast } = Desk.ui;
    const K = Desk.setk;

    function render(box) {
        let active = true;
        const isWindows = window.glaDOS.platform === 'win32';
        const content = h('div.set-stack', h('p.muted.small', '加载中...'));
        box.append(K.title('运行环境', '配置 Agent 默认参数、运行时和外部服务；填写完成后点击保存，测试和重启不会自动提交。', 'manual'), content);

        async function load() {
            try {
                const config = await Desk.api.get('/api/config/agent');
                if (!active) return;
                const node = h('input.input', { type: 'text', value: config.nodeExecutablePath || '',
                    placeholder: '留空使用 PATH', 'aria-label': 'Node.js 路径', dataset: { role: 'node-path' } });
                const python = h('input.input', { type: 'text', value: config.pythonExecutablePath || '',
                    placeholder: '留空使用 PATH', 'aria-label': 'Python 路径', dataset: { role: 'python-path' } });
                const number = (value, label, min, max, step = '1') => h('input.input', {
                    type: 'number', value: value == null ? '' : String(value), min: String(min), max: String(max), step,
                    'aria-label': label,
                });
                const temperature = number(config.temperature, '温度参数', 0, 2, '0.1');
                const maxToolIterations = number(config.maxToolIterations, '最大工具迭代次数', 1, 1000);
                const readTimeout = number(config.readTimeoutSeconds, 'LLM 读取超时（秒）', 30, 3600);
                const execTimeout = number(config.execTimeoutSeconds, '命令执行超时（秒）', 5, 3600);
                const hookTimeout = number(config.hookTimeoutSeconds, 'Hook 脚本超时（秒）', 5, 3600);
                const bridgeTimeout = number(config.pluginBridgeTimeoutSeconds, '插件桥接超时（秒）', 5, 3600);
                const subagentTimeout = number(config.subagentMaxExecutionMinutes, '子代理最长执行时间（分钟）', 1, 120);
                const imageAutoApprove = number(config.imageAutoApproveCost, '生图成本自动放行阈值（元）', 0, 1000, '0.01');
                const videoAutoApprove = number(config.videoAutoApproveCost, '视频成本自动放行阈值（元）', 0, 10000, '0.01');
                const visionRetention = number(config.visionContextRetentionCount, '改图上下文保留张数', 0, 20);
                const heartbeat = K.sw(config.heartbeatEnabled === true, null, { 'aria-label': '启用 AI 主动检查' });
                const heartbeatInterval = number(config.heartbeatIntervalMinutes || 30, '主动检查间隔（分钟）', 1, 1440);
                const feedback = K.sw(config.feedbackEnabled === true, null, { 'aria-label': '启用反馈收集' });
                const promptOptimization = K.sw(config.promptOptimizationEnabled === true, null, { 'aria-label': '启用 Prompt 优化' });
                const reflection = K.sw(config.reflectionEnabled === true, null, { 'aria-label': '启用工具反思' });
                const evolutionInterval = number(config.evolutionIntervalHours || 6, '进化周期（小时）', 1, 168);
                const harnessEnabled = K.sw(config.harnessEnabled !== false, null, { 'aria-label': '启用 Harness' });
                const harnessAutoRoute = K.sw(config.harnessAutoRouteEnabled === true, null, { 'aria-label': '启用自动选型路由' });
                const harnessThreshold = number(config.harnessAutoRouteConfidenceThreshold ?? 0.6, '自动路由最低置信度', 0, 1, '0.05');
                const harnessArchitecture = h('select.input', { 'aria-label': '协同模式' },
                    h('option', { value: '' }, '动态选型（推荐）'), h('option', { value: 'LOOP' }, 'LOOP 循环驱动'),
                    h('option', { value: 'GRAPH' }, 'GRAPH 图执行'), h('option', { value: 'MICROKERNEL' }, 'MICROKERNEL 微内核'),
                    h('option', { value: 'MULTI_AGENT' }, 'MULTI_AGENT 多智能体'));
                harnessArchitecture.value = config.harnessDefaultArchitecture || '';
                const harnessWorkers = number(config.harnessWorkerPoolSize || 4, '微内核 Worker 池', 1, 32);
                const harnessBudget = number(config.harnessTeamBudgetTokens ?? config.harnessBudgetTokens ?? 0, '团队 Token 预算', 0, 100000000);
                const harnessConflict = h('select.input', { 'aria-label': '团队资源冲突策略' },
                    h('option', { value: 'REJECT' }, '拒绝冲突任务'), h('option', { value: 'QUEUE' }, '排队等待资源'),
                    h('option', { value: 'SERIAL' }, '团队资源任务串行'));
                harnessConflict.value = config.harnessResourceConflictPolicy || 'REJECT';
                const market = h('select.input', { 'aria-label': '市场来源' }, h('option', { value: 'clawhub' }, 'ClawHub'), h('option', { value: 'custom' }, '自定义市场'));
                market.value = config.marketSelection === 'custom' ? 'custom' : 'clawhub';
                const marketUrl = h('input.input', { type: 'url', value: config.customMarketplaceUrl || '', placeholder: 'https://example.com/skills/registry.json', 'aria-label': '自定义市场 URL' });
                const feedbackUrl = h('input.input', { type: 'url', value: config.feedbackServerUrl || '', placeholder: 'http://127.0.0.1:10087', 'aria-label': '反馈服务器地址' });
                const backend = h('select.input', { 'aria-label': 'Windows 命令执行策略', dataset: { role: 'exec-backend' } },
                    h('option', { value: 'AUTO' }, '自动选择'), h('option', { value: 'WSL' }, 'WSL'),
                    h('option', { value: 'POWERSHELL' }, 'PowerShell'), h('option', { value: 'CMD' }, 'CMD'));
                backend.value = config.execBackend || 'AUTO';
                const distro = h('select.input', { 'aria-label': 'WSL 发行版', dataset: { role: 'wsl-distro' } },
                    h('option', { value: '' }, '使用默认发行版'));
                const wslWorkingDirectory = h('select.input', { 'aria-label': 'WSL 工作目录策略', dataset: { role: 'wsl-working-directory' } },
                    h('option', { value: 'AUTO' }, '自动映射当前工作区'));
                wslWorkingDirectory.value = config.wslWorkingDirectoryMode || 'AUTO';
                const status = h('div.muted.small', { 'aria-live': 'polite', dataset: { role: 'runtime-status' } });
                const shells = h('div.muted.small', { dataset: { role: 'shell-status' } });
                const currentShell = h('div.muted.small', { dataset: { role: 'current-shell' } },
                    isWindows ? '当前命令执行后端由 Windows 执行策略决定。' : '当前命令执行：系统 shell。');
                const runtimeValues = () => ({ nodeExecutablePath: node.value.trim(), pythonExecutablePath: python.value.trim(),
                    ...(isWindows ? { execBackend: backend.value, wslDistribution: distro.value, wslWorkingDirectoryMode: wslWorkingDirectory.value } : {}) });
                const values = () => ({
                    ...runtimeValues(),
                    temperature: Number(temperature.value), maxToolIterations: Number(maxToolIterations.value),
                    readTimeoutSeconds: Number(readTimeout.value), execTimeoutSeconds: Number(execTimeout.value),
                    hookTimeoutSeconds: Number(hookTimeout.value), pluginBridgeTimeoutSeconds: Number(bridgeTimeout.value),
                    subagentMaxExecutionMinutes: Number(subagentTimeout.value), imageAutoApproveCost: Number(imageAutoApprove.value || 0),
                    videoAutoApproveCost: Number(videoAutoApprove.value || 0), visionContextRetentionCount: Number(visionRetention.value),
                    heartbeatEnabled: heartbeat.querySelector('input').checked, heartbeatIntervalMinutes: Number(heartbeatInterval.value),
                    feedbackEnabled: feedback.querySelector('input').checked, promptOptimizationEnabled: promptOptimization.querySelector('input').checked,
                    reflectionEnabled: reflection.querySelector('input').checked, evolutionIntervalHours: Number(evolutionInterval.value),
                    harnessEnabled: harnessEnabled.querySelector('input').checked, harnessAutoRouteEnabled: harnessAutoRoute.querySelector('input').checked,
                    harnessAutoRouteConfidenceThreshold: Number(harnessThreshold.value), harnessDefaultArchitecture: harnessArchitecture.value,
                    harnessWorkerPoolSize: Number(harnessWorkers.value), harnessTeamBudgetTokens: Number(harnessBudget.value),
                    harnessResourceConflictPolicy: harnessConflict.value, marketSelection: market.value,
                    customMarketplaceUrl: marketUrl.value.trim(),
                    feedbackServerUrl: feedbackUrl.value.trim(),
                });
                let savedValues = values();
                let requestId = 0;
                async function check(refreshShells = false) {
                    const id = ++requestId;
                    status.textContent = '正在检测...';
                    try {
                        const result = await Desk.api.post('/api/config/runtime-check', {
                        ...runtimeValues(), refreshShells, workspace: config.workspace || '', probeDistroCapabilities: refreshShells
                    });
                        if (id !== requestId) return;
                        const label = (name, item) => `${name}: ${item && item.available ? item.version : (item && item.message || '不可用')}`;
                        status.textContent = `${label('Node.js', result.node)}; ${label('Python', result.python)}`;
                        const detected = (result.shells || []).map((shell) => {
                            const distros = (shell.distros || []).map((name) =>
                                `${name}${shell.defaultDistro === name ? '（默认）' : ''}${shell.distroVersions?.[name] ? ` WSL ${shell.distroVersions[name]}` : ''}`).join(', ');
                            return `${shell.id}: ${shell.available ? (shell.version || '已安装') : shell.message}${distros ? ` (${distros})` : ''}`;
                        }).join('; ');
                        shells.textContent = detected ? `检测结果（仅供参考，尚不支持切换）：${detected}` : '';
                        const environment = result.executionEnvironment || {};
                        distro.replaceChildren(h('option', { value: '' }, '使用默认发行版'),
                            ...(environment.distros || []).map((item) => h('option', { value: item.name }, item.name + (item.defaultDistro ? '（默认）' : ''))));
                        if (!distro.value || !Array.from(distro.options).some((option) => option.value === distro.value)) {
                            distro.value = config.wslDistribution || '';
                        }
                        if (isWindows) {
                            distro.disabled = backend.value !== 'WSL' || !environment.wsl?.available;
                        }
                    } catch (e) { if (id === requestId) status.textContent = K.errMsg(e, '检测失败'); }
                }
                if (isWindows) backend.addEventListener('change', () => { distro.disabled = backend.value !== 'WSL'; });
                const save = K.btn('保存', async () => {
                    ++requestId;
                    save.disabled = true;
                    try {
                        const currentValues = values();
                        const changes = Object.fromEntries(Object.entries(currentValues).filter(([key, value]) => value !== savedValues[key]));
                        if (Object.keys(changes).length) await Desk.api.put('/api/config/agent', changes);
                        savedValues = currentValues;
                        toast('运行环境已保存', 'success');
                        await check();
                    } catch (e) { status.textContent = K.errMsg(e, '保存失败'); }
                    finally { save.disabled = false; }
                }, 'btn-primary', { dataset: { role: 'runtime-save' } });
                const windowsFields = isWindows ? [
                    K.field('Windows 命令执行策略', backend, '只影响后续新建的命令执行计划。'),
                    K.field('WSL 发行版', distro, '留空使用探测到的默认发行版。'),
                    K.field('WSL 工作目录策略', wslWorkingDirectory, '决定命令在 WSL 中使用 Windows 路径还是映射后的 Linux 路径。')
                ] : [];
                const collapsible = (id, title, ...children) => {
                    const details = K.details(title, ...children);
                    details.dataset.group = id;
                    return details;
                };
                content.replaceChildren(h('div.set-form.set-env-groups',
                    collapsible('agent', 'AI 回复与执行参数',
                    K.field('温度参数', temperature, '范围 0～2；越低越稳定，越高越发散。'),
                    K.field('最大工具迭代次数', maxToolIterations, '一次请求中连续调用工具的最大轮数。'),
                    K.field('LLM 读取超时（秒）', readTimeout),
                    K.field('命令执行超时（秒）', execTimeout),
                    K.field('Hook 脚本超时（秒）', hookTimeout),
                    K.field('插件桥接超时（秒）', bridgeTimeout),
                    K.field('子代理最长执行时间（分钟）', subagentTimeout),
                    K.field('生图成本自动放行阈值（元）', imageAutoApprove, '设为 0 表示每次都人工确认。'),
                    K.field('视频成本自动放行阈值（元）', videoAutoApprove, '设为 0 表示每次都人工确认。'),
                    K.field('改图上下文保留张数', visionRetention)),
                    collapsible('maintenance', 'AI 主动检查',
                    K.row({ title: '启用主动检查', desc: '按周期检查工作区、待办事项和潜在问题；不会触发自动记忆整理。', control: heartbeat }),
                    K.field('主动检查间隔（分钟）', heartbeatInterval)),
                    collapsible('evolution', '自动进化与反思',
                    K.row({ title: '反馈收集', desc: '收集质量反馈供后续优化使用。', control: feedback }),
                    K.row({ title: 'Prompt 优化', desc: '定期生成优化方案，仍需人工审批才会应用。', control: promptOptimization }),
                    K.row({ title: '工具反思', desc: '分析工具调用失败并生成修复方案。', control: reflection }),
                    K.field('进化周期（小时）', evolutionInterval)),
                    collapsible('harness', '高级协作设置（Harness）',
                    K.row({ title: '启用 Harness', desc: '统一任务分解与执行。', control: harnessEnabled }),
                    K.row({ title: '自动选型路由', desc: '按任务特征自动选择协同模式。', control: harnessAutoRoute }),
                    K.field('自动路由最低置信度', harnessThreshold),
                    K.field('协同模式', harnessArchitecture),
                    K.field('微内核 Worker 池', harnessWorkers),
                    K.field('团队 Token 预算', harnessBudget, '0 表示不限制。'),
                    K.field('团队资源冲突策略', harnessConflict)),
                    collapsible('services', '技能市场与外部服务',
                    K.field('市场来源', market),
                    K.field('自定义市场 URL', marketUrl, '仅在市场来源选择“自定义市场”时生效。'),
                    K.field('反馈服务器地址', feedbackUrl, '修改后立即影响“帮助与反馈”的提交目标。')),
                    collapsible('runtime', '运行时与命令执行',
                    K.field('Node.js', node, '可执行文件或包含 bin 的绝对目录。'),
                    K.field('Python', python, '可执行文件或虚拟环境的绝对目录。'),
                    ...windowsFields,
                    currentShell, shells, h('div.set-actions', K.btn('检测', () => check(true)))),
                    status, h('div.set-actions', save)));
                await check();
            } catch (e) {
                if (active) content.replaceChildren(Desk.ui.errorBox(K.errMsg(e, '加载失败')));
            }
        }
        load();
        return () => { active = false; };
    }

    Desk.settings.register({ id: 'environment', title: '运行环境', icon: 'terminal', order: 26, render });
})();
