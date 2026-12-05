// GLaDOS Web Console - Cron Module

GLaDOSConsole.prototype.loadCronJobs = async function () {
        const list = document.getElementById('cronList');
        document.getElementById('addCronBtn').onclick = () => this.showAddCronModal();
        document.getElementById('refreshCronBtn').onclick = () => this.loadCronJobs();
        this.renderListLoading(list);
        try {
            // ARC-02：列表请求按页面 key 串行化，连续点击刷新时旧响应作废。
            const response = await this.guardedRequest('cron:list', '/api/cron');
            if (!response) return;
            if (!response.ok) {
                this.handleListLoadFailure(list, this.getHttpState(response), { detail: await this.getResponseErrorMessage(response, `定时任务加载失败（${response.status}）`), onRetry: () => this.loadCronJobs() });
                return;
            }
            const jobs = await response.json();
            if (jobs.length === 0) {
                this.markListDataLoaded(list);
                this.renderDataState(list, 'empty', { emptyTitle: '未配置定时任务', emptyDetail: '定时任务会按计划自动向智能体发送消息。点击“+ 添加任务”创建第一个任务。' });
                return;
            }

            list.replaceChildren(...jobs.map(job => this.createCronJobElement(job)));
            this.markListDataLoaded(list);
    } catch (error) {
        GLaDOSLogger.error('Failed to load cron jobs:', error);
        this.handleListLoadFailure(list, 'error', { detail: error.message, onRetry: () => this.loadCronJobs() });
    }

};

/**
 * 把“every Ns”与常见 5 段 cron 表达式转成人类可读描述。
 * 无法识别时明确返回“自定义计划”，由调用方附上原表达式，不猜测语义。
 */
GLaDOSConsole.prototype.describeCronSchedule = function (schedule) {
    const raw = String(schedule == null ? '' : schedule).trim();
    if (!raw) return { text: '未设置计划', raw: '', known: false };

    const everyMatch = raw.match(/^every\s+(\d+)\s*s$/i);
    if (everyMatch) {
        const seconds = Number(everyMatch[1]);
        const readable = this.describeDurationSeconds(seconds);
        return { text: seconds > 0 ? `每 ${readable}` : '未设置计划', raw, known: seconds > 0 };
    }

    const fields = raw.split(/\s+/);
    if (fields.length === 5) {
        const [minute, hour, dayOfMonth, month, dayOfWeek] = fields;
        const minuteStep = minute.match(/^\*\/(\d+)$/);
        if (minuteStep && hour === '*' && dayOfMonth === '*' && month === '*' && dayOfWeek === '*') {
            return { text: `每 ${minuteStep[1]} 分钟`, raw, known: true };
        }
        if (/^\d+$/.test(minute) && hour === '*' && dayOfMonth === '*' && month === '*' && dayOfWeek === '*') {
            return { text: `每小时第 ${minute} 分`, raw, known: true };
        }
        const hourStep = hour.match(/^\*\/(\d+)$/);
        if (/^\d+$/.test(minute) && hourStep && dayOfMonth === '*' && month === '*' && dayOfWeek === '*') {
            return { text: `每 ${hourStep[1]} 小时（第 ${minute} 分）`, raw, known: true };
        }
        const time = /^\d+$/.test(minute) && /^\d+$/.test(hour)
            ? `${String(hour).padStart(2, '0')}:${String(minute).padStart(2, '0')}` : null;
        if (time && dayOfMonth === '*' && month === '*' && dayOfWeek === '*') {
            return { text: `每天 ${time}`, raw, known: true };
        }
        if (time && dayOfMonth === '*' && month === '*' && /^[0-7](,[0-7])*$/.test(dayOfWeek)) {
            const weekNames = ['周日', '周一', '周二', '周三', '周四', '周五', '周六', '周日'];
            const days = [...new Set(dayOfWeek.split(',').map(d => weekNames[Number(d) % 7]))].join('、');
            return { text: `每${days} ${time}`, raw, known: true };
        }
        if (time && /^\d+$/.test(dayOfMonth) && month === '*' && dayOfWeek === '*') {
            return { text: `每月 ${dayOfMonth} 日 ${time}`, raw, known: true };
        }
        return { text: '自定义计划', raw, known: false };
    }
    return { text: '自定义计划', raw, known: false };
};

GLaDOSConsole.prototype.describeDurationSeconds = function (seconds) {
    const total = Math.max(0, Number(seconds) || 0);
    if (total && total % 86400 === 0) return `${total / 86400} 天`;
    if (total && total % 3600 === 0) return `${total / 3600} 小时`;
    if (total && total % 60 === 0) return `${total / 60} 分钟`;
    return `${total} 秒`;
};

GLaDOSConsole.prototype.formatCronNextRun = function (nextRun) {
    const ms = Number(nextRun);
    if (!Number.isFinite(ms) || ms <= 0) return null;
    const date = new Date(ms);
    if (Number.isNaN(date.getTime())) return null;
    const pad = value => String(value).padStart(2, '0');
    return `${date.getFullYear()}/${pad(date.getMonth() + 1)}/${pad(date.getDate())} ${pad(date.getHours())}:${pad(date.getMinutes())}`;
};

GLaDOSConsole.prototype.createCronJobElement = function (job) {
        const id = typeof job.id === 'string' ? job.id : '';
        const item = document.createElement('div');
        const info = document.createElement('div');
        const name = document.createElement('div');
        const meta = document.createElement('div');
        const raw = document.createElement('div');
        const message = document.createElement('div');
        const badge = document.createElement('span');
        const actions = document.createElement('div');
        const toggle = document.createElement('button');
        const remove = document.createElement('button');

        item.className = 'cron-item';
        info.className = 'cron-info';
        name.className = 'cron-name';
        meta.className = 'cron-meta';
        raw.className = 'cron-raw';
        message.className = 'cron-message';
        badge.className = `badge ${job.enabled ? 'badge-success' : 'badge-disabled'}`;
        actions.className = 'cron-actions';
        toggle.className = 'btn btn-secondary btn-sm';
        remove.className = 'btn btn-danger btn-sm';

        name.textContent = String(job.name || '未命名任务');

        // 先给人类可读时间，再保留原表达式用于排障；时区与下次执行只用已有字段，不造值。
        const schedule = this.describeCronSchedule(job.schedule);
        const nextRunText = this.formatCronNextRun(job.nextRun);
        const metaParts = [schedule.text];
        metaParts.push(nextRunText
            ? `下次执行：${nextRunText}（${this.getLocalTimezoneLabel(new Date(Number(job.nextRun)))}）`
            : (job.enabled ? '下次执行：待调度器返回' : '下次执行：任务已禁用'));
        meta.textContent = metaParts.join(' · ');
        if (schedule.raw && !schedule.known) raw.textContent = `原计划：${schedule.raw}`;
        raw.hidden = !raw.textContent;

        const fullMessage = String(job.message || '');
        message.textContent = fullMessage;
        message.hidden = !fullMessage;
        message.title = fullMessage;

        badge.textContent = job.enabled ? '已启用' : '已禁用';
        toggle.textContent = job.enabled ? '禁用' : '启用';
        remove.textContent = '删除';

        if (!id) {
            toggle.disabled = true;
            remove.disabled = true;
        } else {
            toggle.addEventListener('click', () => this.toggleCronJob(id, !job.enabled));
            remove.addEventListener('click', () => this.deleteCronJob(id));
        }

        info.append(name, meta, raw, message);
        actions.append(toggle, remove);
        item.append(info, badge, actions);
        return item;
};

GLaDOSConsole.prototype.showAddCronModal = function () {
        this.showModal('添加定时任务', `
            <div class="form-group">
                <label>任务名称</label>
                <input class="form-control" id="cronName" placeholder="请输入任务名称">
            </div>
            <div class="form-group">
                <label>任务消息</label>
                <textarea class="form-control" id="cronMessage" rows="3" placeholder="发送给 Agent 的任务消息"></textarea>
            </div>
            <div class="form-group">
                <label>调度类型</label>
                <select class="form-control" id="cronType">
                    <option value="every">每隔 X 秒</option>
                    <option value="cron">Cron 表达式</option>
                </select>
            </div>
            <div class="form-group" id="cronEveryGroup">
                <label>间隔时间（秒）</label>
                <input class="form-control" id="cronEvery" type="number" value="3600">
            </div>
            <div class="form-group" id="cronExprGroup" style="display:none;">
                <label>Cron 表达式</label>
                <input class="form-control" id="cronExpr" placeholder="0 8 * * *">
            </div>
            <div class="form-group">
                <label>通道（可选）</label>
                <input class="form-control" id="cronChannel" placeholder="例如：qqbot, dingtalk（留空使用默认通道）">
            </div>
            <div class="form-group">
                <label>目标 / 聊天 ID（可选）</label>
                <input class="form-control" id="cronTo" placeholder="QQ 示例：qqbot:c2c:<openid> 或 qqbot:group:<group_openid>">
            </div>

        `, async () => {
            const data = {
                name: document.getElementById('cronName').value,
                message: document.getElementById('cronMessage').value
            };
            if (document.getElementById('cronType').value === 'every') {
                data.everySeconds = parseInt(document.getElementById('cronEvery').value);
            } else {
                data.cron = document.getElementById('cronExpr').value;
            }
            const channel = document.getElementById('cronChannel').value.trim();
            const to = document.getElementById('cronTo').value.trim();
            if (channel) data.channel = channel;
            if (to) data.to = to;
            const response = await this.authFetch('/api/cron', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(data)
            });
            if (!response.ok) {
                throw new Error(`Failed to create cron job: ${response.status}`);
            }
            this.loadCronJobs();
        });

        // 切换调度类型显示
        document.getElementById('cronType').addEventListener('change', (e) => {
            document.getElementById('cronEveryGroup').style.display = e.target.value === 'every' ? '' : 'none';
            document.getElementById('cronExprGroup').style.display = e.target.value === 'cron' ? '' : 'none';
        });

        document.getElementById('cronType').onchange = (e) => {
            document.getElementById('cronEveryGroup').style.display = e.target.value === 'every' ? 'block' : 'none';
            document.getElementById('cronExprGroup').style.display = e.target.value === 'cron' ? 'block' : 'none';
        };
};

GLaDOSConsole.prototype.toggleCronJob = async function (id, enabled) {
    try {
        const response = await this.authFetch(`/api/cron/${encodeURIComponent(id)}/enable`, {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ enabled })
        });
        if (!response.ok) {
            throw new Error(`Failed to update cron job: ${response.status}`);
        }
        this.loadCronJobs();
    } catch (error) {
        GLaDOSLogger.error('Failed to update cron job:', error);
        this.showToast('更新定时任务失败', 'error');
    }
};

GLaDOSConsole.prototype.deleteCronJob = async function (id) {
        if (!await this.customConfirm('确定要删除此任务吗？', '删除定时任务', '删除', '取消')) return;
    try {
        const response = await this.authFetch(`/api/cron/${encodeURIComponent(id)}`, { method: 'DELETE' });
        if (!response.ok) {
            throw new Error(`Failed to delete cron job: ${response.status}`);
        }
        this.loadCronJobs();
    } catch (error) {
        GLaDOSLogger.error('Failed to delete cron job:', error);
        this.showToast('删除定时任务失败', 'error');
    }
};
