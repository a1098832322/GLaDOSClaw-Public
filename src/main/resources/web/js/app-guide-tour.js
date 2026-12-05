// GLaDOS Web Console - Embedded, state-driven operation guide.
// This guide only points at existing controls. It never submits a form or
// invokes an action with an external side effect on the user's behalf.
(function () {
    const VERSION = '2026-09-13.v1';
    const STORAGE_KEY = 'glados_embedded_guide_v1';
    const tasks = [
        {
            id: 'provider', page: 'models', label: '配置一个提供商',
            title: '先配置提供商', body: '提供商保存成功后，下一步才能登记可用模型。请在页面中完成配置并自行保存。',
            selector: '#page-models #providersGrid, #page-models #addProviderBtn',
            ready: () => Boolean(document.querySelector('#page-models .provider-card')),
            targetPage: 'models'
        },
        {
            id: 'model', page: 'model-management', label: '登记一个模型',
            title: '登记一个模型', body: '把提供商返回的模型登记到模型管理中。这里的“下一步”只代表已观察到模型记录，不会自动创建。',
            selector: '#page-model-management #addModelMgmtBtn, #page-model-management .model-name-cell',
            ready: () => Boolean(document.querySelector('#page-model-management .model-name-cell')),
            targetPage: 'model-management'
        },
        {
            id: 'activate', page: 'models', label: '确认当前激活模型',
            title: '确认当前激活模型', body: '选择模型并确认页面显示为已保存。指引不会替你点击保存，也不会发起测试请求。',
            selector: '#page-models #activeModelBadge, #page-models #saveModelBtn',
            ready: () => {
                const badge = document.getElementById('activeModelBadge');
                return Boolean(badge && !/[:：]\s*-$/.test(badge.textContent.trim()));
            },
            targetPage: 'models'
        },
        {
            id: 'chat', page: 'chat', label: '开始首次对话',
            title: '开始首次对话', body: '输入框已经准备好。请由你决定内容并点击发送；指引不会代发消息或触发计费操作。',
            selector: '#page-chat #chatInput, #page-chat .chat-input',
            ready: () => Boolean(document.querySelector('#page-chat #chatInput, #page-chat .chat-input')),
            targetPage: 'chat'
        },
        {
            id: 'security-audit', page: 'security-audit', label: '查看安全审计记录',
            title: '学会查看安全审计', body: '审计页记录每次需审批操作的请求、命中规则与决策结果，可按时间与主体筛选。这里只读展示，不会修改任何配置。',
            selector: '#page-security-audit #securityAuditFilters, #page-security-audit #securityAuditRefreshBtn',
            ready: () => Boolean(document.querySelector('#page-security-audit #securityAuditFilters')),
            targetPage: 'security-audit'
        }
    ];

    const blankState = () => ({
        version: VERSION,
        enabled: true,
        hasChoice: false,
        started: false,
        dismissed: false,
        currentTask: tasks[0].id,
        completed: []
    });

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

    const readState = () => {
        const all = readAll();
        const value = all[identityKey()];
        if (!value || typeof value !== 'object') return blankState();
        return Object.assign(blankState(), value, {
            version: VERSION,
            completed: Array.isArray(value.completed) ? value.completed.filter(id => tasks.some(task => task.id === id)) : []
        });
    };

    const writeState = (state) => {
        try {
            const all = readAll();
            all[identityKey()] = state;
            localStorage.setItem(STORAGE_KEY, JSON.stringify(all));
            return true;
        } catch (_) {
            return false;
        }
    };

    GLaDOSConsole.prototype.initEmbeddedGuide = function () {
        if (this._embeddedGuideInitialized) return;
        const root = document.getElementById('embeddedGuide');
        if (!root) return;
        this._embeddedGuideInitialized = true;
        this._embeddedGuideState = readState();
        this._embeddedGuideLastFocus = null;

        const welcome = document.getElementById('embeddedGuideWelcome');
        const step = document.getElementById('embeddedGuideStep');
        const taskList = document.getElementById('embeddedGuideTaskList');
        const overlay = document.getElementById('embeddedGuideOverlay');
        const spotlight = document.getElementById('embeddedGuideSpotlight');
        let spotlightPositioned = false;
        const setHidden = (element, hidden) => { if (element) element.hidden = hidden; };
        const persist = () => {
            const ok = writeState(this._embeddedGuideState);
            this._embeddedGuideStorageAvailable = ok;
            return ok;
        };
        const focusLater = (element) => window.setTimeout(() => element?.focus(), 0);
        const clearTarget = () => {
            setHidden(overlay, true);
            spotlightPositioned = false;
            document.querySelectorAll('.embedded-guide-target').forEach(target => target.classList.remove('embedded-guide-target'));
        };
        // 目标被 overflow 容器折叠或滚出视野时，getBoundingClientRect 仍返回
        // 几何位置，聚光灯会画在滚动容器外的空白处。逐层求交集得到可见矩形。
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
            // 再与视口求交：滚出窗口的目标同样视为不可见。
            const left = Math.max(rect.left, 0);
            const top = Math.max(rect.top, 0);
            const right = Math.min(rect.right, window.innerWidth);
            const bottom = Math.min(rect.bottom, window.innerHeight);
            if (right - left <= 4 || bottom - top <= 4) return null;
            return { left, top, right, bottom, width: right - left, height: bottom - top };
        };
        // 遮罩挖孔：聚光灯盒罩住目标的可见部分，巨大投影把页面其余部分压暗。
        const spotlightTarget = (target) => {
            if (!overlay || !spotlight || !target) { setHidden(overlay, true); return; }
            const rect = getVisibleRect(target);
            if (!rect) { setHidden(overlay, true); return; }
            const pad = 6;
            // 页面切换或异步列表渲染会让目标在同一帧内重新排版。首次定位
            // 必须立即贴合目标，避免遮罩已经可见但聚光灯仍停留在旧位置；
            // 用户滚动时仍使用 CSS transition 保持平滑跟随。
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
        // 提示卡贴近目标：优先放在下方，放不下翻转到上方，并钳制在视口内；
        // 没有目标时清除内联定位，回退到默认的右上角。
        const anchorStepCard = (target) => {
            if (!step) return;
            if (!target) {
                ['left', 'top', 'right'].forEach(prop => step.style.removeProperty(prop));
                return;
            }
            const rect = target.getBoundingClientRect();
            const width = step.offsetWidth || 380;
            const height = step.offsetHeight || 280;
            const margin = 12;
            const gap = 14;
            let top = rect.bottom + gap;
            if (top + height > window.innerHeight - margin) top = rect.top - height - gap;
            top = Math.min(Math.max(top, margin), Math.max(window.innerHeight - height - margin, margin));
            let left = rect.left + rect.width / 2 - width / 2;
            left = Math.min(Math.max(left, margin), Math.max(window.innerWidth - width - margin, margin));
            step.style.left = `${left}px`;
            step.style.top = `${top}px`;
            step.style.right = 'auto';
        };
        const hide = (returnFocus = true) => {
            clearTarget();
            this._embeddedGuideObserver?.disconnect();
            setHidden(root, true);
            setHidden(welcome, true);
            setHidden(step, true);
            if (returnFocus && this._embeddedGuideLastFocus?.isConnected) focusLater(this._embeddedGuideLastFocus);
            this._embeddedGuideLastFocus = null;
        };
        // 安全/审批等高优先级交互打开时，主动收起首次指引，避免两个浮层叠加。
        this.dismissEmbeddedGuideForOverlay = () => {
            if (!root.hidden) hide(false);
        };
        const showRoot = (focusElement) => {
            // 与页面级提示互斥：任务流展示时不允许页面级提示卡叠加。
            if (typeof this.hidePageGuide === 'function') this.hidePageGuide(false);
            if (root.hidden || !this._embeddedGuideLastFocus?.isConnected) {
                this._embeddedGuideLastFocus = document.activeElement;
            }
            root.dataset.guidePage = this.currentPage || '';
            if (this._embeddedGuideObserver && pageContainer) {
                this._embeddedGuideObserver.observe(pageContainer, { childList: true, subtree: true });
            }
            setHidden(root, false);
            if (focusElement) focusLater(focusElement);
        };
        const renderTaskList = () => {
            if (!taskList) return;
            taskList.replaceChildren(...tasks.map((task, index) => {
                const item = document.createElement('li');
                item.dataset.taskId = task.id;
                const marker = document.createElement('span');
                marker.className = 'embedded-guide-task-marker';
                marker.textContent = this._embeddedGuideState.completed.includes(task.id) ? '✓' : String(index + 1);
                const copy = document.createElement('span');
                copy.textContent = task.label;
                item.append(marker, copy);
                item.classList.toggle('is-complete', this._embeddedGuideState.completed.includes(task.id));
                return item;
            }));
        };
        const currentTask = () => tasks.find(task => task.id === this._embeddedGuideState.currentTask) || tasks[0];
        const markCompletedIfReady = (task) => {
            if (!task.ready()) return false;
            if (!this._embeddedGuideState.completed.includes(task.id)) {
                this._embeddedGuideState.completed.push(task.id);
                persist();
            }
            return true;
        };
        const renderStep = () => {
            const task = currentTask();
            if (!task || !step) return;
            clearTarget();
            const target = document.querySelector(task.selector);
            const onPage = this.currentPage === task.page;
            const ready = onPage && markCompletedIfReady(task);
            const progress = tasks.indexOf(task) + 1;
            document.getElementById('embeddedGuideStepProgress').textContent = `第 ${progress} 步，共 ${tasks.length} 步`;
            document.getElementById('embeddedGuideStepTitle').textContent = task.title;
            const status = document.getElementById('embeddedGuideStepStatus');
            const next = document.getElementById('embeddedGuideNextBtn');
            if (!onPage) {
                status.textContent = `当前页为“${this.getPageTitle(this.currentPage)}”，指引已暂停。`;
                next.textContent = `打开${this.getPageTitle(task.page)}`;
                next.disabled = false;
            } else if (!target) {
                status.textContent = '目标控件尚未加载，刷新当前页面后可继续。';
                next.textContent = '重新检查';
                next.disabled = false;
            } else if (ready) {
                target.classList.add('embedded-guide-target');
                status.textContent = '已观察到当前步骤的页面状态。';
                next.textContent = progress === tasks.length ? '完成' : '下一步';
                next.disabled = false;
            } else {
                target.classList.add('embedded-guide-target');
                status.textContent = '完成页面中的操作并确认成功状态后，指引会推进。';
                next.textContent = '重新检查';
                next.disabled = false;
            }
            if (onPage && target) {
                const activePage = target.closest('.page.active');
                const pageIsMoving = activePage?.getAnimations?.().some(animation => animation.playState === 'running');
                if (pageIsMoving) {
                    // 页面进入动画会暂时改变目标的 getBoundingClientRect。等动画
                    // 完成后再显示聚光灯，避免它按旧位置出现并短暂偏离目标。
                    spotlightTarget(null);
                    anchorStepCard(null);
                    requestAnimationFrame(renderStep);
                    return;
                }
                if (!getVisibleRect(target) && !this._embeddedGuideRevealing) {
                    this._embeddedGuideRevealing = true;
                    target.scrollIntoView({ block: 'center', inline: 'nearest' });
                    requestAnimationFrame(() => {
                        this._embeddedGuideRevealing = false;
                        renderStep();
                    });
                    return;
                }
                if (!getVisibleRect(target)) {
                    status.textContent = '目标控件在当前视野外，滚动页面后可继续。';
                    next.disabled = false;
                    spotlightTarget(null);
                    anchorStepCard(null);
                    renderTaskList();
                    return;
                }
                spotlightTarget(target);
                anchorStepCard(target);
            } else {
                spotlightTarget(null);
                anchorStepCard(null);
            }
            renderTaskList();
        };
        const showStep = (shouldFocus = true) => {
            if (!this._embeddedGuideState.enabled) return;
            showRoot(shouldFocus ? document.getElementById('embeddedGuideStepClose') : null);
            setHidden(welcome, true);
            setHidden(step, false);
            renderStep();
        };
        const showWelcome = (shouldFocus = true) => {
            showRoot(shouldFocus ? document.getElementById('embeddedGuideStartBtn') : null);
            setHidden(overlay, true);
            setHidden(welcome, false);
            setHidden(step, true);
            renderTaskList();
        };
        document.getElementById('embeddedGuideStartBtn')?.addEventListener('click', () => {
            this._embeddedGuideState.started = true;
            this._embeddedGuideState.dismissed = false;
            persist();
            showStep();
        });
        document.getElementById('embeddedGuideSkipBtn')?.addEventListener('click', () => {
            this._embeddedGuideState.dismissed = true;
            this._embeddedGuideState.hasChoice = true;
            persist();
            hide();
        });
        document.getElementById('embeddedGuideWelcomeClose')?.addEventListener('click', () => {
            this._embeddedGuideState.dismissed = true;
            persist();
            hide();
        });
        document.getElementById('embeddedGuideStepClose')?.addEventListener('click', () => hide());
        document.getElementById('embeddedGuideLaterBtn')?.addEventListener('click', () => hide());
        document.getElementById('embeddedGuideNextBtn')?.addEventListener('click', () => {
            const task = currentTask();
            if (this.currentPage !== task.page) {
                this.navigateTo(task.page);
                return;
            }
            if (!markCompletedIfReady(task)) {
                renderStep();
                return;
            }
            const index = tasks.indexOf(task);
            if (index >= tasks.length - 1) {
                this._embeddedGuideState.dismissed = true;
                persist();
                hide();
                return;
            }
            this._embeddedGuideState.currentTask = tasks[index + 1].id;
            persist();
            renderStep();
        });
        document.getElementById('guideLaunchBtn')?.addEventListener('click', () => {
            if (!this._embeddedGuideState.enabled) {
                this.showToast('操作指引已关闭，请先在环境配置中重新开启', 'info');
                return;
            }
            // 页头「?」优先重播当前页的页面级提示（页面配置了提示且任务流
            // 未在展示时接管）；其余页面保持任务流行为。
            if (typeof this.replayPageGuide === 'function' && this.replayPageGuide()) return;
            // A visible welcome card may already have been auto-opened. Treat
            // an explicit header launch as the new focus origin.
            this._embeddedGuideLastFocus = document.activeElement;
            this._embeddedGuideState.dismissed = false;
            if (this._embeddedGuideState.started) showStep();
            else showWelcome();
        });
        document.addEventListener('keydown', event => {
            if (event.key !== 'Escape' || root.hidden) return;
            event.preventDefault();
            hide();
        });
        window.addEventListener('resize', () => { if (!root.hidden) renderStep(); });
        // 页面滚动时保持聚光灯与提示卡贴住目标（capture 覆盖内部滚动容器）。
        window.addEventListener('scroll', () => {
            if (root.hidden || !this._embeddedGuideState.started) return;
            const task = currentTask();
            const target = this.currentPage === task.page ? document.querySelector(task.selector) : null;
            spotlightTarget(target);
            anchorStepCard(target);
        }, true);
        this.refreshEmbeddedGuide = (page) => {
            // 环境配置是持续编辑页：未开始步骤的欢迎卡（自动弹出或手动打开）
            // 在进入该页时让位收起，需要时可通过页头入口重新打开。
            // 这也让“初始化与 hash 导航的时序差”收敛到同一结果，避免竞态。
            if (page === 'environments' && !this._embeddedGuideState.started && !root.hidden) {
                hide(false);
                return;
            }
            if (root.hidden || !this._embeddedGuideState.started || page !== this.currentPage) return;
            renderStep();
        };
        const pageContainer = document.getElementById('dynamic-pages-container');
        if (pageContainer && window.MutationObserver) {
            this._embeddedGuideObserver = new MutationObserver(() => {
                if (!root.hidden && this._embeddedGuideState.started) renderStep();
            });
            this._embeddedGuideObserver.observe(pageContainer, { childList: true, subtree: true });
        }
        this.bindGuideSettings = () => {
            const toggle = document.getElementById('guideSettingToggle');
            if (!toggle || toggle.dataset.bound === 'true') return;
            toggle.dataset.bound = 'true';
            toggle.checked = this._embeddedGuideState.enabled;
            toggle.addEventListener('change', () => {
                this._embeddedGuideState.enabled = toggle.checked;
                this._embeddedGuideState.hasChoice = true;
                this._embeddedGuideState.dismissed = !toggle.checked;
                if (!persist()) this.showToast('本次无法保存指引偏好，业务不受影响', 'info');
                if (!toggle.checked) {
                    hide(false);
                    if (typeof this.hidePageGuide === 'function') this.hidePageGuide(false);
                }
            });
            document.getElementById('guideReplayCurrentBtn')?.addEventListener('click', () => {
                this._embeddedGuideState.enabled = true;
                this._embeddedGuideState.started = true;
                this._embeddedGuideState.dismissed = false;
                this._embeddedGuideState.currentTask = tasks.find(task => task.page === this.currentPage)?.id || tasks[0].id;
                toggle.checked = true;
                persist();
                showStep();
            });
            document.getElementById('guideResetProgressBtn')?.addEventListener('click', () => {
                if (!window.confirm('确认重置本人操作指引进度？')) return;
                // 重置语义 = 全部指引重新来：页面级首次提示的已读状态一并清空。
                if (typeof this.resetPageGuide === 'function') this.resetPageGuide();
                this._embeddedGuideState = blankState();
                this._embeddedGuideState.hasChoice = true;
                persist();
                toggle.checked = true;
                this.showToast('本人进度已重置', 'success');
                hide(false);
                showWelcome();
            });
        };
        this.bindGuideSettings();
        renderTaskList();
        // 环境配置属于持续编辑页面，自动弹出的欢迎卡会遮挡正在编辑的字段；
        // 该页只保留页头入口由用户主动打开。已开始步骤的任务连续性不受影响。
        const autoOpenAllowed = this.currentPage !== 'environments';
        if (this._embeddedGuideState.enabled && !this._embeddedGuideState.dismissed) {
            if (this._embeddedGuideState.started) showStep(false);
            else if (autoOpenAllowed) showWelcome(false);
        }
    };
})();
