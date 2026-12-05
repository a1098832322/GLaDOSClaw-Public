/**
 * 本轮执行状态栏（TurnExecutionStatusBar）。
 *
 * 位置：主对话输入框正上方，以及团队群聊输入区上方，属于输入区布局流的一部分，
 * 不使用覆盖聊天内容的悬浮层。
 *
 * 数据归属：状态栏只展示服务端给出的当前轮次（turnId / rootExecutionId）归属的执行对象。
 * 计划、子代理和后台任务统一收敛到一个按 taskId 去重的状态存储中，
 * 终态优先（已落终态的任务不会被后续刷新改回运行中），轮询与推送走同一套状态映射。
 * 上一轮仍在运行的任务不计入当前轮次列表，只在状态栏附近保留低干扰提示。
 */
(function () {
    'use strict';

    /** 轮询间隔：与既有的后台任务投影保持一致。 */
    var TURN_STATUS_POLL_MS = 2500;
    /** 团队模式数据量更大，降低频率。 */
    var TEAM_TURN_STATUS_POLL_MS = 5000;
    /** 折叠偏好只存本地，任务归属一律以服务端为准。 */
    var EXPANDED_PREF_KEY = 'glados_turn_status_expanded';
    /** 同一帧内的多次状态更新合并渲染，避免输入区抖动与焦点丢失。 */
    var RENDER_COALESCE_MS = 120;

    GLaDOSConsole.prototype.ensureTurnStatusState = function () {
        if (this._turnStatus) return this._turnStatus;
        var expanded = false;
        try {
            expanded = localStorage.getItem(EXPANDED_PREF_KEY) === '1';
        } catch (_) {
            expanded = false;
        }
        this._turnStatus = {
            sessionId: null,
            turn: null,
            items: new Map(),
            expanded: expanded,
            showOtherTurns: false,
            expandedItems: new Set(),
            error: null,
            taskError: null,
            // 本地已提交新一轮、但后端尚未开始执行的窗口：期间不把上一轮重新显示出来。
            awaitingSince: 0,
            ignoredRootExecutionId: null,
            inFlight: false,
            renderTimer: null,
            signature: null,
            team: null
        };
        return this._turnStatus;
    };

    // ==================== 轮次查询与轮询 ====================

    /** 聊天页进入时启动轮次投影；离开聊天页时自动停止。 */
    GLaDOSConsole.prototype.startTurnStatusRefresh = function () {
        var self = this;
        if (this._turnStatusTimer) return;
        var state = this.ensureTurnStatusState();
        state.sessionId = this.chatSessionId;
        if (!this._turnStatusConnectionHandlersBound) {
            this._turnStatusConnectionHandlersBound = true;
            window.addEventListener('online', function () { self.refreshTurnStatus(); });
            window.addEventListener('offline', function () { self.refreshTurnStatus(); });
        }
        this.refreshTurnStatus();
        this._turnStatusTimer = setInterval(function () {
            if (self.currentPage !== 'chat' || !document.getElementById('turnStatus')) {
                self.stopTurnStatusRefresh();
                return;
            }
            self.refreshTurnStatus();
        }, TURN_STATUS_POLL_MS);
    };

    GLaDOSConsole.prototype.stopTurnStatusRefresh = function () {
        if (this._turnStatusTimer) {
            clearInterval(this._turnStatusTimer);
            this._turnStatusTimer = null;
        }
    };

    /** 兼容既有调用名：后台任务投影现在由统一状态栏承担。 */
    GLaDOSConsole.prototype.startSubagentTaskRefresh = function () {
        this.startTurnStatusRefresh();
    };

    /**
     * 刷新当前轮次与归属任务。
     *
     * @param {{silent?: boolean}} [options] silent 用于新一轮建立后的静默刷新
     */
    GLaDOSConsole.prototype.refreshTurnStatus = async function (options) {
        var state = this.ensureTurnStatusState();
        var opts = options || {};
        if (state.inFlight) return;
        state.inFlight = true;
        var sessionId = this.chatSessionId;
        if (state.sessionId && state.sessionId !== sessionId) {
            // 会话切换后轮次归属整体失效，不能把上一个会话的任务带过来。
            this.resetTurnStatusForSession();
        }
        state.sessionId = sessionId;
        try {
            var response = await this.authFetch(
                '/api/turns/current?sessionId=' + encodeURIComponent(sessionId),
                { cache: 'no-store', suppressNetworkError: true });
            if (this.chatSessionId !== sessionId) return;
            if (!response.ok) {
                // 查询失败只标记“暂时无法刷新”，不清空已知的稳定状态。
                state.error = await this.getResponseErrorMessage(response, '无法刷新本轮任务');
                this.renderTurnStatus();
                return;
            }
            var info = await response.json();
            this.applyTurnStatusTurn(info);
            // 任务数据沿用已有的后台任务投影，保证 SSE/轮询使用同一份状态映射。
            await this.refreshSubagentTasks({ render: false });
            if (this.chatSessionId !== sessionId) return;
            state.error = state.taskError || null;
            this.renderTurnStatus();
        } catch (error) {
            state.error = '网络异常，暂时无法刷新本轮任务';
            GLaDOSLogger.warn('Failed to refresh turn status:', error);
            this.renderTurnStatus();
        } finally {
            state.inFlight = false;
        }
    };

    /** 合并服务端轮次信息；终态优先，且不在新一轮尚未开始时回退显示上一轮。 */
    GLaDOSConsole.prototype.applyTurnStatusTurn = function (info) {
        var state = this.ensureTurnStatusState();
        if (!info || typeof info !== 'object') return;
        if (info.hasTurn === false || !info.rootExecutionId) {
            if (!state.awaitingSince) state.turn = null;
            return;
        }
        if (state.awaitingSince && info.rootExecutionId === state.ignoredRootExecutionId) {
            // 后端还在收尾上一轮：本地已经提交了新消息，不能把上一轮重新显示出来。
            return;
        }
        var previous = state.turn;
        if (!previous || previous.rootExecutionId !== info.rootExecutionId) {
            // 新轮次：清空上一轮的展示，但绝不取消上一轮仍在运行的任务。
            state.items.clear();
            state.expandedItems.clear();
            state.showOtherTurns = false;
            state.awaitingSince = 0;
            state.ignoredRootExecutionId = null;
            state.turn = {
                turnId: info.turnId || '',
                rootExecutionId: info.rootExecutionId,
                state: info.state || 'RUNNING',
                startedAt: Number(info.startedAt || 0),
                endedAt: Number(info.endedAt || 0)
            };
            return;
        }
        // 同一轮次：终态一旦产生不得回到运行中。
        var incoming = info.state || previous.state;
        if (previous.state !== 'RUNNING' && incoming === 'RUNNING') return;
        previous.state = incoming;
        previous.turnId = info.turnId || previous.turnId;
        previous.endedAt = Number(info.endedAt || previous.endedAt || 0);
    };

    /**
     * 用户提交新消息：本地立即切换到新轮次视图。
     * 是否真正进入执行流程以后端记录为准，输入框变化、收起面板或刷新页面都不会触发。
     */
    GLaDOSConsole.prototype.beginTurnStatusTurn = function (sessionId) {
        var state = this.ensureTurnStatusState();
        state.ignoredRootExecutionId = state.turn ? state.turn.rootExecutionId : null;
        state.awaitingSince = Date.now();
        state.turn = null;
        state.items.clear();
        state.expandedItems.clear();
        state.showOtherTurns = false;
        state.error = null;
        state.sessionId = sessionId || this.chatSessionId;
        this.renderTurnStatus();
    };

    /**
     * 流式请求未被服务端接受时撤销本地的“等待新轮次”标记。
     * 旧轮次是否仍为当前轮次重新交给服务端判断，避免上传/鉴权失败后永久隐藏旧任务。
     */
    GLaDOSConsole.prototype.cancelPendingTurnStatusTurn = function () {
        var state = this.ensureTurnStatusState();
        if (!state.awaitingSince) return;
        state.awaitingSince = 0;
        state.ignoredRootExecutionId = null;
        state.turn = null;
        state.items.clear();
        state.expandedItems.clear();
        state.showOtherTurns = false;
        state.error = null;
        this.refreshTurnStatus();
    };

    /** 会话切换：轮次归属随会话变化，必须整体重置，不能沿用上一会话的任务。 */
    GLaDOSConsole.prototype.resetTurnStatusForSession = function () {
        var state = this.ensureTurnStatusState();
        state.turn = null;
        state.items.clear();
        state.expandedItems.clear();
        state.showOtherTurns = false;
        state.error = null;
        state.awaitingSince = 0;
        state.ignoredRootExecutionId = null;
        state.sessionId = this.chatSessionId;
        this.renderTurnStatus();
    };

    // ==================== 任务聚合（去重 + 终态优先） ====================

    /**
     * 把一个任务合并进存储：同一 taskId 只保留一份，终态优先。
     */
    GLaDOSConsole.prototype.mergeTurnStatusTask = function (task) {
        var state = this.ensureTurnStatusState();
        if (!task || !task.taskId) return;
        var taskId = String(task.taskId);
        var existing = state.items.get(taskId);
        if (existing && this.subagentStateMeta(existing.state).terminal) {
            // 终态优先：已落终态的任务保留第一个终态，不被后续运行中或另一个终态覆盖，
            // 只补充轨迹、结果等非状态字段。
            state.items.set(taskId, Object.assign({}, existing, {
                events: (task.events && task.events.length) ? task.events : existing.events,
                result: task.result || existing.result,
                failureDetail: existing.failureDetail || task.failureDetail
            }));
            return;
        }
        state.items.set(taskId, Object.assign({}, existing || {}, task, { taskId: taskId }));
    };

    /**
     * 将主对话 SSE 的子代理事件归一化为轮询任务投影。
     *
     * SSE 事件可能先于 /api/turns/current 返回，也可能因网络重排晚于终态事件；
     * 因此这里只暂存有明确 root 的事件，事件轨迹按 sequence/eventId 去重，状态仍由
     * mergeTurnStatusTask 统一执行终态优先规则。
     */
    GLaDOSConsole.prototype.mergeTurnStatusStreamEvent = function (event) {
        var state = this.ensureTurnStatusState();
        if (!event || !event.taskId) return;
        var taskId = String(event.taskId);
        var root = String(event.rootExecutionId || '');
        if (!root || (state.turn && state.turn.rootExecutionId
                && root !== String(state.turn.rootExecutionId))) return;
        if (state.awaitingSince && state.ignoredRootExecutionId
                && root === String(state.ignoredRootExecutionId)) return;

        var incomingState = String(event.state || (event.type === 'SUBAGENT_END'
            ? (event.success === false ? 'FAILED' : 'SUCCEEDED') : 'RUNNING')).toUpperCase();
        var existing = state.items.get(taskId);
        var events = existing && Array.isArray(existing.events) ? existing.events.slice() : [];
        var eventKey = event.eventId ? 'id:' + event.eventId : 'seq:' + String(event.sequence || 0);
        var eventRecord = {
            eventId: event.eventId || '',
            sequence: Number(event.sequence || 0),
            timestamp: Number(event.timestamp || Date.now()),
            state: incomingState,
            phase: event.phase || '',
            summary: event.content || event.result || event.phase || incomingState
        };
        var eventIndex = -1;
        for (var index = 0; index < events.length; index += 1) {
            var candidate = events[index];
            var candidateKey = candidate.eventId ? 'id:' + candidate.eventId : 'seq:' + String(candidate.sequence || 0);
            if (candidateKey === eventKey) { eventIndex = index; break; }
        }
        if (eventIndex >= 0) events[eventIndex] = Object.assign({}, events[eventIndex], eventRecord);
        else events.push(eventRecord);
        events.sort(function (a, b) {
            return Number(a.sequence || 0) - Number(b.sequence || 0)
                || Number(a.timestamp || 0) - Number(b.timestamp || 0);
        });

        this.mergeTurnStatusTask({
            taskId: taskId,
            label: event.label || event.task || (existing && existing.label) || '子代理',
            state: incomingState,
            phase: event.phase || (existing && existing.phase) || '',
            effectiveMode: (existing && existing.effectiveMode) || 'sync',
            rootExecutionId: root,
            parentExecutionId: event.parentExecutionId || (existing && existing.parentExecutionId) || '',
            sessionId: event.sessionId || (existing && existing.sessionId) || '',
            attribution: 'known',
            result: event.result || (existing && existing.result) || '',
            events: events
        });
        this.scheduleTurnStatusRender();
    };

    /**
     * 用一次成功查询的结果重建本轮归属集合：只有 rootExecutionId 等于当前轮次的任务进入列表。
     *
     * @param {Array} tasks 服务端返回的、当前用户在当前会话可见的任务
     */
    GLaDOSConsole.prototype.applyTurnStatusTasks = function (tasks) {
        var state = this.ensureTurnStatusState();
        var root = state.turn ? state.turn.rootExecutionId : null;
        var list = (Array.isArray(tasks) ? tasks : []).filter(function (task) {
            return root && String(task.rootExecutionId || '') === String(root);
        });
        // 先合并，再删除本次查询中已不存在的运行中条目：终态条目保留，避免“查询抖动”丢历史。
        list.forEach(function (task) { this.mergeTurnStatusTask(task); }, this);
        var seen = new Set(list.map(function (task) { return String(task.taskId); }));
        state.items.forEach(function (item, taskId) {
            if (seen.has(taskId)) return;
            if (this.subagentStateMeta(item.state).terminal) return;
            state.items.delete(taskId);
        }, this);
    };

    /**
     * 当前会话可见的任务快照（用于区分本轮 / 其他轮次 / 归属未知）。
     *
     * <p>其他会话（如 CLI 或其他 Web 会话）的任务不会混入：只有会话标识一致、
     * 或历史任务缺少会话标识无法归属时，才进入状态栏的“其他轮次 / 归属未知”分组。</p>
     */
    GLaDOSConsole.prototype.applyTurnStatusTaskSnapshot = function (tasks) {
        var state = this.ensureTurnStatusState();
        var sessionId = this.chatSessionId;
        var list = (Array.isArray(tasks) ? tasks : []).filter(function (task) {
            var taskSession = String(task.sessionId || '');
            if (!taskSession) return true;
            return !sessionId || taskSession === String(sessionId);
        });
        state.allTasks = list.map(function (task) {
            return {
                taskId: String(task.taskId || ''),
                label: task.label || '',
                state: task.state || 'UNKNOWN',
                rootExecutionId: String(task.rootExecutionId || ''),
                attribution: task.attribution || (task.rootExecutionId ? 'known' : 'unknown'),
                planId: task.planId || '',
                planVersion: Number(task.planVersion || 0),
                teamId: task.teamId || ''
            };
        }).filter(function (task) { return task.taskId; });
        this.applyTurnStatusTasks(list);
    };

    /**
     * 按轮次归属拆分任务：当前轮 / 其他轮次与归属未知。
     * 归属未知（旧版本任务缺少 rootExecutionId）不会被静默算进当前轮次。
     */
    GLaDOSConsole.prototype.partitionTurnStatusTasks = function () {
        var state = this.ensureTurnStatusState();
        var root = state.turn ? String(state.turn.rootExecutionId) : '';
        var current = [];
        state.items.forEach(function (item) {
            if (root && String(item.rootExecutionId || '') === root) current.push(item);
        });
        var others = (state.allTasks || []).filter(function (task) {
            return !root || String(task.rootExecutionId || '') !== root;
        });
        return { current: current, others: others };
    };

    /** 其他轮次中仍在运行的任务数量（不含终态）。 */
    GLaDOSConsole.prototype.countRunningOutsideTurnStatus = function () {
        var self = this;
        var tasks = this.ensureTurnStatusState().allTasks || [];
        var currentRoot = this.ensureTurnStatusState().turn
            ? String(this.ensureTurnStatusState().turn.rootExecutionId) : '';
        return tasks.filter(function (task) {
            if (String(task.rootExecutionId || '') === currentRoot) return false;
            return !self.subagentStateMeta(task.state).terminal;
        }).length;
    };

    // ==================== 计划聚合 ====================

    /**
     * 把本轮任务投影为计划进度：同一 planId 的任务构成一个计划，
     * 已完成任务数 / 任务总数即计划进度，失败任务作为阻塞原因。
     */
    GLaDOSConsole.prototype.buildTurnStatusPlans = function (items) {
        var self = this;
        var plans = new Map();
        (items || []).forEach(function (item) {
            if (!item.planId) return;
            var key = String(item.planId) + '#' + Number(item.planVersion || 0);
            if (!plans.has(key)) {
                plans.set(key, {
                    planId: String(item.planId),
                    planVersion: Number(item.planVersion || 0),
                    total: 0, done: 0, running: 0, blocked: 0, blockers: [], steps: []
                });
            }
            var plan = plans.get(key);
            var meta = self.subagentStateMeta(item.state);
            plan.total += 1;
            plan.steps.push({ taskId: item.taskId, label: item.label || item.taskId, state: item.state });
            if (item.state === 'SUCCEEDED') plan.done += 1;
            else if (meta.terminal) {
                plan.blocked += 1;
                if (item.failureDetail || item.failureCode) {
                    plan.blockers.push(item.failureDetail || item.failureCode);
                }
            } else plan.running += 1;
        });
        return Array.from(plans.values());
    };

    // ==================== 渲染 ====================

    /** 合并同一帧内的多次更新，避免输入区抖动。 */
    GLaDOSConsole.prototype.scheduleTurnStatusRender = function () {
        var self = this;
        var state = this.ensureTurnStatusState();
        if (state.renderTimer) return;
        state.renderTimer = setTimeout(function () {
            state.renderTimer = null;
            self.renderTurnStatus();
        }, RENDER_COALESCE_MS);
    };

    GLaDOSConsole.prototype.isTurnStatusExpanded = function () {
        return Boolean(this.ensureTurnStatusState().expanded);
    };

    GLaDOSConsole.prototype.toggleTurnStatus = function (force) {
        var state = this.ensureTurnStatusState();
        state.expanded = typeof force === 'boolean' ? force : !state.expanded;
        try {
            localStorage.setItem(EXPANDED_PREF_KEY, state.expanded ? '1' : '0');
        } catch (_) { /* 本地存储不可用时只影响偏好记忆 */ }
        // 两个入口（主对话 / 团队）共用同一折叠偏好；各自渲染各自持有的容器。
        this.renderTurnStatus();
        this.renderTeamTurnStatus();
    };

    GLaDOSConsole.prototype.toggleTurnStatusItem = function (taskId) {
        var state = this.ensureTurnStatusState();
        var key = String(taskId || '');
        if (!key) return;
        if (state.expandedItems.has(key)) state.expandedItems.delete(key);
        else state.expandedItems.add(key);
        this.renderTurnStatus();
    };

    GLaDOSConsole.prototype.toggleTurnStatusOtherTurns = function () {
        var state = this.ensureTurnStatusState();
        state.showOtherTurns = !state.showOtherTurns;
        if (state.showOtherTurns) state.expanded = true;
        this.renderTurnStatus();
    };

    /**
     * 状态栏动作入口：取消/重试复用既有权限、幂等与恢复确认规则。
     */
    GLaDOSConsole.prototype.handleTurnStatusAction = async function (action, taskId) {
        if (action === 'copy-id') {
            await this.copyTurnStatusTaskId(taskId);
            return;
        }
        await this.handleSubagentTaskAction(action, taskId);
        this.refreshTurnStatus();
    };

    GLaDOSConsole.prototype.copyTurnStatusTaskId = async function (taskId) {
        var id = String(taskId || '');
        if (!id) return;
        try {
            if (navigator.clipboard && navigator.clipboard.writeText) {
                await navigator.clipboard.writeText(id);
                this.showToast('已复制任务 ID', 'success');
                return;
            }
        } catch (_) { /* 回退到手动提示 */ }
        this.showToast('任务 ID：' + id, 'info', 6000);
    };

    /**
     * 就地更新状态栏 DOM：节点复用（尤其是收起按钮与实时区域）而不是整段重建，
     * 这样频繁的状态更新既不会抖动输入区，也不会让焦点丢失。
     */
    GLaDOSConsole.prototype.renderTurnStatus = function () {
        var container = document.getElementById('turnStatus');
        if (!container) return;
        var state = this.ensureTurnStatusState();
        var partition = this.partitionTurnStatusTasks();
        var plans = this.buildTurnStatusPlans(partition.current);
        var subagents = partition.current.filter(this.isSyncSubagentTask, this);
        var background = partition.current.filter(function (item) {
            return !this.isSyncSubagentTask(item);
        }, this);
        var attention = this.countTurnStatusAttention(partition.current);
        var outsideRunning = this.countRunningOutsideTurnStatus();
        var hasContent = partition.current.length > 0 || outsideRunning > 0 || Boolean(state.error);

        if (!hasContent) {
            // 无本轮任务且没有需要提示的上一轮任务时不显示状态栏，不占用输入区高度。
            container.hidden = true;
            state.signature = null;
            return;
        }
        container.hidden = false;

        var signature = JSON.stringify({
            expanded: state.expanded,
            showOtherTurns: state.showOtherTurns,
            error: state.error,
            turn: state.turn ? state.turn.state : null,
            outside: outsideRunning,
            items: partition.current.map(function (item) {
                return [item.taskId, item.state, item.phase || '', this.subagentStateMeta(item.state).label];
            }, this),
            others: state.showOtherTurns ? partition.others.map(function (item) {
                return [item.taskId, item.state, item.attribution || ''];
            }) : [],
            expandedItems: Array.from(state.expandedItems)
        });
        if (signature === state.signature) return;
        state.signature = signature;

        var nodes = this.ensureTurnStatusNodes(container);
        var active = document.activeElement;
        var focusKey = active && container.contains(active) ? active.getAttribute('data-focus-key') : null;

        nodes.toggle.setAttribute('aria-expanded', String(state.expanded));
        nodes.toggle.innerHTML =
            '<span class="turn-status-caret" aria-hidden="true">▶</span>' +
            '<span class="turn-status-summary">' + this.buildTurnStatusSummary(plans, subagents, background) + '</span>' +
            '<span class="turn-status-summary-action" aria-hidden="true">' + (state.expanded ? '收起 ▲' : '展开 ▼') + '</span>';
        // 截断的视觉摘要之外，给辅助技术一份完整文本。
        nodes.live.textContent = this.buildTurnStatusSummaryText(plans, subagents, background, attention);

        if (state.expanded) {
            nodes.panel.hidden = false;
            nodes.panel.innerHTML = this.buildTurnStatusPanelHtml(plans, subagents, background, partition.others);
        } else {
            nodes.panel.hidden = true;
            nodes.panel.replaceChildren();
        }

        nodes.stale.hidden = outsideRunning <= 0;
        if (outsideRunning > 0) {
            nodes.stale.innerHTML = '<span aria-hidden="true">↻</span><span>上一轮后台任务仍在运行 · ' +
                outsideRunning + '，点击查看（不计入本轮）</span>';
        }

        if (focusKey) {
            var restored = container.querySelector('[data-focus-key="' + focusKey + '"]');
            if (restored && typeof restored.focus === 'function') restored.focus();
        }
    };

    /** 建立（或复用）状态栏的常驻节点：收起摘要按钮、面板、上一轮提示与实时区域。 */
    GLaDOSConsole.prototype.ensureTurnStatusNodes = function (container) {
        var toggle = container.querySelector('.turn-status-toggle');
        if (!toggle) {
            toggle = document.createElement('button');
            toggle.type = 'button';
            toggle.id = 'turnStatusToggle';
            toggle.className = 'turn-status-toggle';
            toggle.setAttribute('aria-controls', 'turnStatusPanel');
            toggle.setAttribute('data-app-action', 'toggle-turn-status');
            toggle.setAttribute('data-focus-key', 'toggle');
            container.appendChild(toggle);
        }
        var panel = container.querySelector('.turn-status-panel');
        if (!panel) {
            panel = document.createElement('div');
            panel.id = 'turnStatusPanel';
            panel.className = 'turn-status-panel';
            panel.setAttribute('role', 'region');
            panel.setAttribute('aria-label', '本轮执行');
            container.appendChild(panel);
        }
        var stale = container.querySelector('.turn-status-stale');
        if (!stale) {
            stale = document.createElement('button');
            stale.type = 'button';
            stale.id = 'turnStatusStaleHint';
            stale.className = 'turn-status-stale';
            stale.setAttribute('data-app-action', 'toggle-turn-status-others');
            stale.setAttribute('data-focus-key', 'stale');
            container.appendChild(stale);
        }
        var live = container.querySelector('.turn-status-visually-hidden');
        if (!live) {
            live = document.createElement('span');
            live.className = 'turn-status-visually-hidden';
            live.setAttribute('role', 'status');
            live.setAttribute('aria-live', 'polite');
            container.appendChild(live);
        }
        return { toggle: toggle, panel: panel, stale: stale, live: live };
    };

    GLaDOSConsole.prototype.buildTurnStatusSummary = function (plans, subagents, background) {
        var parts = [];
        var planDone = plans.reduce(function (sum, plan) { return sum + plan.done; }, 0);
        var planTotal = plans.reduce(function (sum, plan) { return sum + plan.total; }, 0);
        if (planTotal > 0) {
            parts.push('<span class="turn-status-summary-part">计划 ' + planDone + '/' + planTotal + '</span>');
        }
        if (subagents.length) {
            parts.push('<span class="turn-status-summary-part">子代理 <span class="turn-status-summary-count">' +
                subagents.length + '</span></span>');
        }
        if (background.length) {
            parts.push('<span class="turn-status-summary-part">后台任务 <span class="turn-status-summary-count">' +
                background.length + '</span></span>');
        }
        if (this.ensureTurnStatusState().error) {
            parts.push('<span class="turn-status-alert error"><span aria-hidden="true">!</span>刷新失败</span>');
            return parts.join('');
        }
        var attention = this.countTurnStatusAttention(subagents.concat(background));
        if (attention) {
            parts.push('<span class="turn-status-alert"><span aria-hidden="true">!</span>' + attention + ' 项需处理</span>');
        }
        if (!parts.length) parts.push('<span class="turn-status-summary-part">本轮暂无执行项目</span>');
        return parts.join('');
    };

    /** 完整摘要文本：供辅助技术读取，不受视觉截断影响。 */
    GLaDOSConsole.prototype.buildTurnStatusSummaryText = function (plans, subagents, background, attention) {
        var planTotal = plans.reduce(function (sum, plan) { return sum + plan.total; }, 0);
        var planDone = plans.reduce(function (sum, plan) { return sum + plan.done; }, 0);
        var text = '本轮执行：';
        if (planTotal > 0) text += '计划 ' + planDone + '/' + planTotal + '；';
        text += '子代理 ' + subagents.length + '；后台任务 ' + background.length + '。';
        if (attention) text += attention + ' 项需要人工处理。';
        return text;
    };

    /** 需要人工关注的项目数：失败、等待审批、取消、超时、恢复待确认。 */
    GLaDOSConsole.prototype.countTurnStatusAttention = function (items) {
        var self = this;
        return (items || []).filter(function (item) {
            var meta = self.subagentStateMeta(item.state);
            return meta.terminal && item.state !== 'SUCCEEDED';
        }).length;
    };

    GLaDOSConsole.prototype.isSyncSubagentTask = function (item) {
        return String((item && item.effectiveMode) || '') === 'sync';
    };

    GLaDOSConsole.prototype.buildTurnStatusPanelHtml = function (plans, subagents, background, others) {
        var html = '<div class="turn-status-panel-head">本轮执行</div>';
        if (this.ensureTurnStatusState().error) {
            html += '<div class="turn-status-notice is-error" role="status">' +
                this.escapeHtml(this.ensureTurnStatusState().error) +
                '<button type="button" class="btn btn-secondary turn-status-retry" data-app-action="refresh-turn-status">重试</button>' +
                '</div>';
        }
        if (plans.length) html += this.buildTurnStatusPlanGroupHtml(plans);
        if (subagents.length) html += this.buildTurnStatusTaskGroupHtml('子代理', subagents, 'subagents');
        if (background.length) html += this.buildTurnStatusTaskGroupHtml('后台任务', background, 'background');
        if (!plans.length && !subagents.length && !background.length) {
            html += '<div class="turn-status-empty" role="status">本轮暂无可展示的执行项目。</div>';
        }
        html += this.buildTurnStatusOtherTurnsHtml(others);
        return html;
    };

    GLaDOSConsole.prototype.buildTurnStatusPlanGroupHtml = function (plans) {
        var self = this;
        var done = plans.reduce(function (sum, plan) { return sum + plan.done; }, 0);
        var total = plans.reduce(function (sum, plan) { return sum + plan.total; }, 0);
        var html = '<section class="turn-status-group" aria-labelledby="turnStatusPlanTitle">' +
            '<h3 class="turn-status-group-title" id="turnStatusPlanTitle">计划 ' + done + '/' + total +
            '<span class="turn-status-group-progress">（' + plans.length + ' 个计划）</span></h3>' +
            '<ul class="turn-status-list">';
        plans.forEach(function (plan) {
            var blocked = plan.blockers.length
                ? '<div class="turn-status-reason">阻塞原因：' + self.escapeHtml(plan.blockers.join('；')) + '</div>' : '';
            html += '<li class="turn-status-item">' +
                '<div class="turn-status-item-main">' +
                '<span class="turn-status-item-name">' + self.escapeHtml(plan.planId) +
                ' <span class="turn-status-group-progress">v' + plan.planVersion + '</span></span>' +
                '<div class="turn-status-item-meta">已完成 ' + plan.done + ' · 进行中 ' + plan.running +
                (plan.blocked ? ' · 阻塞 ' + plan.blocked : '') + '</div>' + blocked +
                '</div></li>';
        });
        return html + '</ul></section>';
    };

    GLaDOSConsole.prototype.buildTurnStatusTaskGroupHtml = function (title, items, groupId) {
        var self = this;
        var html = '<section class="turn-status-group" aria-labelledby="turnStatusGroup-' + groupId + '">' +
            '<h3 class="turn-status-group-title" id="turnStatusGroup-' + groupId + '">' + title +
            '<span class="turn-status-group-progress">（' + items.length + '）</span></h3>' +
            '<ul class="turn-status-list">';
        items.forEach(function (item) {
            var meta = self.subagentStateMeta(item.state);
            var expanded = self.ensureTurnStatusState().expandedItems.has(String(item.taskId));
            var phaseLabel = self.subagentPhaseLabel(item.phase);
            var phase = phaseLabel && phaseLabel !== meta.label
                ? '<span>' + self.escapeHtml(phaseLabel) + '</span>' : '';
            var reason = meta.terminal && item.state !== 'SUCCEEDED'
                ? '<div class="turn-status-reason">' + self.escapeHtml(item.failureDetail || item.failureCode || meta.label) + '</div>'
                : '';
            var retryLabel = item.state === 'RECOVERY_REQUIRED' ? '确认后重试' : '重试';
            var actions = '';
            if (!meta.terminal) {
                actions += '<button type="button" class="btn btn-secondary" data-app-action="turn-status-cancel" ' +
                    'data-task-id="' + self.escapeHtml(item.taskId) + '" data-focus-key="cancel-' + self.escapeHtml(item.taskId) + '">取消</button>';
            } else if (meta.retryable) {
                actions += '<button type="button" class="btn btn-secondary" data-app-action="turn-status-retry" ' +
                    'data-task-id="' + self.escapeHtml(item.taskId) + '" data-focus-key="retry-' + self.escapeHtml(item.taskId) + '">' +
                    retryLabel + '</button>';
            }
            actions += '<button type="button" class="btn btn-secondary" data-app-action="turn-status-toggle-detail" ' +
                'data-task-id="' + self.escapeHtml(item.taskId) + '" aria-expanded="' + String(expanded) + '" ' +
                'data-focus-key="detail-' + self.escapeHtml(item.taskId) + '">' + (expanded ? '收起详情' : '查看详情') + '</button>';
            actions += '<button type="button" class="btn btn-secondary" data-app-action="turn-status-copy-id" ' +
                'data-task-id="' + self.escapeHtml(item.taskId) + '" data-focus-key="copy-' + self.escapeHtml(item.taskId) + '">复制 ID</button>';
            html += '<li class="turn-status-item state-' + meta.tone + '">' +
                '<div class="turn-status-item-main">' +
                '<span class="turn-status-item-name">' + self.escapeHtml(item.label || '未命名任务') + '</span>' +
                '<div class="turn-status-item-meta">' +
                '<span class="turn-status-state is-' + meta.tone + '"><span class="turn-status-state-icon" aria-hidden="true">' +
                meta.icon + '</span>' + self.escapeHtml(meta.label) + '</span>' + phase +
                '<span class="turn-status-task-id">' + self.escapeHtml(item.taskId) + '</span>' +
                '</div>' + reason +
                '</div>' +
                '<div class="turn-status-item-actions">' + actions + '</div>' +
                (expanded ? self.buildTurnStatusDetailHtml(item) : '') +
                '</li>';
        });
        return html + '</ul></section>';
    };

    /** 执行轨迹与结果摘要：结果过长时截断，完整内容走既有产物入口。 */
    GLaDOSConsole.prototype.buildTurnStatusDetailHtml = function (item) {
        var self = this;
        var events = Array.isArray(item.events) ? item.events.slice(-8) : [];
        var html = '<div class="turn-status-detail" role="group" aria-label="执行轨迹">';
        if (events.length) {
            html += '<ol class="turn-status-events">' + events.map(function (event) {
                var stateLabel = self.subagentStateMeta(event.state).label;
                var phaseLabel = self.subagentPhaseLabel(event.phase);
                // summary 可能是 SSE 回退的原始状态/阶段码（starting、RUNNING 等），此时改用中文标签
                var summary = String(event.summary || '');
                var text = summary === String(event.state || '') || summary === String(event.phase || '')
                    ? (phaseLabel || '状态更新')
                    : (summary || phaseLabel || '状态更新');
                return '<li>' + self.escapeHtml(text + (stateLabel && stateLabel !== text ? ' · ' + stateLabel : '')) + '</li>';
            }).join('') + '</ol>';
        } else {
            html += '<div>暂无执行轨迹。</div>';
        }
        if (item.result) {
            var text = String(item.result);
            html += '<div class="turn-status-result">' + self.escapeHtml(text.substring(0, 500)) +
                (text.length > 500 ? '…（结果过长，完整内容请在任务详情或产物入口查看）' : '') + '</div>';
        }
        if (item.failureDetail && item.state !== 'SUCCEEDED') {
            html += '<div class="turn-status-reason">失败原因：' + self.escapeHtml(item.failureDetail) + '</div>';
        }
        return html + '</div>';
    };

    /** 其他轮次与归属未知的任务：默认折叠，不计入当前轮次。 */
    GLaDOSConsole.prototype.buildTurnStatusOtherTurnsHtml = function (others) {
        var self = this;
        var state = this.ensureTurnStatusState();
        if (!others.length) return '';
        if (!state.showOtherTurns) {
            return '<section class="turn-status-group">' +
                '<button type="button" class="btn btn-secondary" data-app-action="toggle-turn-status-others" ' +
                'data-focus-key="others-toggle">展开其他轮次与归属未知任务（' + others.length + '）</button>' +
                '</section>';
        }
        var html = '<section class="turn-status-group" aria-labelledby="turnStatusOthersTitle">' +
            '<h3 class="turn-status-group-title" id="turnStatusOthersTitle">其他轮次 / 归属未知' +
            '<span class="turn-status-group-progress">（' + others.length + '，不计入本轮）</span></h3>' +
            '<ul class="turn-status-list">';
        others.forEach(function (item) {
            var meta = self.subagentStateMeta(item.state);
            var root = item.rootExecutionId
                ? self.escapeHtml(item.rootExecutionId)
                : '归属未知（历史任务缺少轮次字段）';
            html += '<li class="turn-status-item state-' + meta.tone + '">' +
                '<div class="turn-status-item-main">' +
                '<span class="turn-status-item-name">' + self.escapeHtml(item.label || item.taskId) + '</span>' +
                '<div class="turn-status-item-meta">' +
                '<span class="turn-status-state is-' + meta.tone + '"><span class="turn-status-state-icon" aria-hidden="true">' +
                meta.icon + '</span>' + self.escapeHtml(meta.label) + '</span>' + root +
                '</div></div></li>';
        });
        return html + '</ul></section>';
    };

    // ==================== 团队模式 ====================

    /** 团队群聊进入时启动团队执行投影。 */
    GLaDOSConsole.prototype.startTeamTurnStatusRefresh = function (teamId) {
        var self = this;
        this.stopTeamTurnStatusRefresh();
        if (!teamId) return;
        this._teamTurnStatusTeamId = teamId;
        var state = this.ensureTurnStatusState();
        state.team = { teamId: teamId, plan: null, members: [], tasks: [], error: null };
        this.refreshTeamTurnStatus();
        this._teamTurnStatusTimer = setInterval(function () {
            if (self.currentPage !== 'teams' || !document.getElementById('teamTurnStatus')) {
                self.stopTeamTurnStatusRefresh();
                return;
            }
            self.refreshTeamTurnStatus();
        }, TEAM_TURN_STATUS_POLL_MS);
    };

    GLaDOSConsole.prototype.stopTeamTurnStatusRefresh = function () {
        if (this._teamTurnStatusTimer) {
            clearInterval(this._teamTurnStatusTimer);
            this._teamTurnStatusTimer = null;
        }
        this._teamTurnStatusTeamId = null;
    };

    /**
     * 团队执行摘要：团队计划进度、成员状态和本轮团队后台任务。
     * 其他团队、其他 planVersion 的历史任务不出现在当前状态栏。
     */
    GLaDOSConsole.prototype.refreshTeamTurnStatus = async function () {
        var self = this;
        var teamId = this._teamTurnStatusTeamId;
        if (!teamId) return;
        var state = this.ensureTurnStatusState();
        if (state.team && state.team.inFlight) return;
        if (!state.team) state.team = { teamId: teamId, plan: null, members: [], tasks: [], error: null };
        state.team.inFlight = true;
        try {
            var responses = await Promise.all([
                this.authFetch('/api/teams/' + encodeURIComponent(teamId), { cache: 'no-store', suppressNetworkError: true }),
                this.authFetch('/api/teams/' + encodeURIComponent(teamId) + '/tasks', { cache: 'no-store', suppressNetworkError: true }),
                this.authFetch('/api/subagents', { cache: 'no-store', suppressNetworkError: true })
            ]);
            if (this._teamTurnStatusTeamId !== teamId) return;
            if (!responses[0].ok || !responses[1].ok) {
                // 查询失败保留上一次已知的稳定状态，只提示暂时无法刷新。
                state.team.error = '暂时无法刷新团队执行状态';
                this.renderTeamTurnStatus();
                return;
            }
            var team = await responses[0].json();
            var board = await responses[1].json();
            var tasks = responses[2].ok ? await responses[2].json() : [];
            state.team.error = null;
            state.team.members = Array.isArray(team.members) ? team.members : [];
            state.team.plan = board && board.plan ? board.plan : null;
            state.team.planTasks = board && Array.isArray(board.tasks) ? board.tasks : [];
            var runtime = team && team.runtime ? team.runtime : (board && board.runtime ? board.runtime : {});
            var generation = Number(runtime.runGeneration || team.runGeneration || board.runGeneration || 0);
            state.team.generation = generation > 0 ? generation : null;
            state.team.rootExecutionId = String(runtime.rootExecutionId || team.rootExecutionId
                || board.rootExecutionId || '');
            var planVersion = state.team.plan ? Number(state.team.plan.version || 0) : null;
            state.team.tasks = (Array.isArray(tasks) ? tasks : []).filter(function (task) {
                if (String(task.teamId || '') !== String(teamId)) return false;
                if (planVersion != null && Number(task.planVersion || 0) > 0
                        && Number(task.planVersion) !== planVersion) return false;
                if (state.team.generation != null && Number(task.generation || 0) > 0
                        && Number(task.generation) !== state.team.generation) return false;
                if (state.team.rootExecutionId && String(task.rootExecutionId || '')
                        && String(task.rootExecutionId) !== state.team.rootExecutionId) return false;
                return true;
            });
            this.renderTeamTurnStatus();
        } catch (error) {
            state.team.error = '网络异常，暂时无法刷新团队执行状态';
            GLaDOSLogger.warn('Failed to refresh team turn status:', error);
            this.renderTeamTurnStatus();
        } finally {
            if (state.team) state.team.inFlight = false;
        }
    };

    GLaDOSConsole.prototype.renderTeamTurnStatus = function () {
        var container = document.getElementById('teamTurnStatus');
        var state = this.ensureTurnStatusState();
        if (!container || !state.team) return;
        var team = state.team;
        var plan = team.plan;
        var planTasks = Array.isArray(team.planTasks) ? team.planTasks : [];
        var doneSteps = planTasks.filter(function (task) { return task.status === 'DONE'; }).length;
        var blockedSteps = planTasks.filter(function (task) { return task.status === 'BLOCKED'; });
        var runningTasks = team.tasks.filter(function (task) {
            return !this.subagentStateMeta(task.state).terminal;
        }, this);
        var attention = team.tasks.filter(function (task) {
            var meta = this.subagentStateMeta(task.state);
            return meta.terminal && task.state !== 'SUCCEEDED';
        }, this).length + blockedSteps.length;

        if (!plan && !team.members.length && !team.tasks.length && !team.error) {
            container.hidden = true;
            container.replaceChildren();
            return;
        }
        container.hidden = false;
        var expanded = state.expanded;
        var parts = [];
        if (plan) {
            parts.push('<span class="turn-status-summary-part">团队计划 ' + doneSteps + '/' + planTasks.length + '</span>');
        }
        if (team.members.length) {
            parts.push('<span class="turn-status-summary-part">成员 <span class="turn-status-summary-count">' +
                team.members.length + '</span></span>');
        }
        if (team.tasks.length) {
            parts.push('<span class="turn-status-summary-part">后台任务 <span class="turn-status-summary-count">' +
                team.tasks.length + '</span></span>');
        }
        if (team.error) {
            parts.push('<span class="turn-status-alert error"><span aria-hidden="true">!</span>刷新失败</span>');
        } else if (attention) {
            parts.push('<span class="turn-status-alert"><span aria-hidden="true">!</span>' + attention + ' 项需处理</span>');
        }
        if (!parts.length) parts.push('<span class="turn-status-summary-part">团队暂无执行项目</span>');

        var nodes = this.ensureTurnStatusNodes(container);
        var active = document.activeElement;
        var focusKey = active && container.contains(active) ? active.getAttribute('data-focus-key') : null;
        nodes.toggle.id = 'teamTurnStatusToggle';
        nodes.toggle.setAttribute('aria-controls', 'teamTurnStatusPanel');
        nodes.toggle.setAttribute('aria-expanded', String(expanded));
        nodes.toggle.innerHTML = '<span class="turn-status-caret" aria-hidden="true">▶</span>' +
            '<span class="turn-status-summary">' + parts.join('') + '</span>' +
            '<span class="turn-status-summary-action" aria-hidden="true">' + (expanded ? '收起 ▲' : '展开 ▼') + '</span>';
        nodes.panel.id = 'teamTurnStatusPanel';
        nodes.panel.setAttribute('aria-label', '团队执行');
        nodes.live.textContent = '团队执行：团队计划 ' + doneSteps + '/' + planTasks.length +
            '；成员 ' + team.members.length + '；后台任务 ' + team.tasks.length +
            (attention ? '；' + attention + ' 项需要人工处理' : '') + '。';
        if (expanded) {
            nodes.panel.hidden = false;
            nodes.panel.innerHTML = this.buildTeamTurnStatusPanelHtml(team, plan, planTasks, runningTasks, blockedSteps);
        } else {
            nodes.panel.hidden = true;
            nodes.panel.replaceChildren();
        }
        // 团队页面没有“上一轮任务”提示，沿用同一组件时保持隐藏。
        nodes.stale.hidden = true;
        if (focusKey) {
            var restored = container.querySelector('[data-focus-key="' + focusKey + '"]');
            if (restored && typeof restored.focus === 'function') restored.focus();
        }
    };

    /** 跳转团队任务看板的入口由团队页面模块提供（app-teams.js 的 openTeamTaskBoard）。 */

    GLaDOSConsole.prototype.buildTeamTurnStatusPanelHtml = function (team, plan, planTasks, runningTasks, blockedSteps) {
        var self = this;
        var html = '<div class="turn-status-panel-head">团队执行</div>';
        if (team.error) {
            html += '<div class="turn-status-notice is-error" role="status">' + this.escapeHtml(team.error) +
                '<button type="button" class="btn btn-secondary turn-status-retry" data-app-action="refresh-team-turn-status">重试</button></div>';
        }
        if (plan) {
            var done = planTasks.filter(function (task) { return task.status === 'DONE'; }).length;
            html += '<section class="turn-status-group" aria-labelledby="teamTurnStatusPlanTitle">' +
                '<h3 class="turn-status-group-title" id="teamTurnStatusPlanTitle">团队计划 ' + done + '/' + planTasks.length +
                '<span class="turn-status-group-progress">' + self.escapeHtml(String(plan.stage || '')) +
                ' · v' + self.escapeHtml(String(plan.version || 1)) + '</span></h3>';
            var blocked = blockedSteps.length
                ? '<div class="turn-status-reason">阻塞步骤：' + self.escapeHtml(blockedSteps.map(function (task) {
                    return task.title || task.id || '';
                }).join('；')) + '</div>' : '';
            html += '<div class="turn-status-item-meta">' + self.escapeHtml(String(plan.goal || '')) + '</div>' + blocked;
            html += '<button type="button" class="btn btn-secondary" data-app-action="open-team-board" ' +
                'data-team-id="' + self.escapeHtml(team.teamId) + '" data-focus-key="team-board">跳转团队看板</button>';
            html += '</section>';
        }
        if (team.members.length) {
            html += '<section class="turn-status-group" aria-labelledby="teamTurnStatusMemberTitle">' +
                '<h3 class="turn-status-group-title" id="teamTurnStatusMemberTitle">成员' +
                '<span class="turn-status-group-progress">（' + team.members.length + '）</span></h3>' +
                '<ul class="turn-status-list">';
            team.members.forEach(function (member) {
                // UX-06：与侧栏共用同一状态投影（中文主状态 + 队列维度，不互相替换），
                // 并带上 teamId 走同一个快照择新，避免侧栏与面板相互覆盖对方的新状态。
                var proj = (typeof self.projectMemberStatus === 'function')
                    ? self.projectMemberStatus(member, team.teamId)
                    : { mainLabel: (member.status || 'idle'), tone: 'idle', queueCount: Number(member.queueSize || 0) };
                var label = proj.mainLabel + (proj.queueCount > 0 ? ' · 排队 ' + proj.queueCount : '');
                var toneClass = (proj.tone === 'busy' || proj.queueCount > 0) ? 'warning' : 'running';
                html += '<li class="turn-status-item"><div class="turn-status-item-main">' +
                    '<span class="turn-status-item-name">' + self.escapeHtml(member.name || member.id || '') + '</span>' +
                    '<div class="turn-status-item-meta"><span class="turn-status-state is-' + toneClass + '">' +
                    self.escapeHtml(label) + '</span>' +
                    (member.isLeader ? '<span>队长</span>' : '') + '</div></div></li>';
            });
            html += '</ul></section>';
        }
        html += this.buildTurnStatusTaskGroupHtml('团队后台任务', team.tasks, 'team-tasks');
        return html;
    };
})();
