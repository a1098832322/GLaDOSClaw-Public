// GLaDOS Web Console - Cron Module

GLaDOSConsole.prototype.loadCronJobs = async function () {
        document.getElementById('addCronBtn').onclick = () => this.showAddCronModal();
        document.getElementById('refreshCronBtn').onclick = () => this.loadCronJobs();
        try {
            const response = await this.authFetch('/api/cron');
            if (!response.ok) {
                throw new Error(`Failed to load cron jobs: ${response.status}`);
            }
            const jobs = await response.json();
            
            const list = document.getElementById('cronList');
            if (jobs.length === 0) {
                list.innerHTML = '<p class="empty-state">未配置定时任务</p>';
                return;
            }
            
            list.replaceChildren(...jobs.map(job => this.createCronJobElement(job)));
        } catch (error) {
            GLaDOSLogger.error('Failed to load cron jobs:', error);
        }

};

GLaDOSConsole.prototype.createCronJobElement = function (job) {
        const id = typeof job.id === 'string' ? job.id : '';
        const item = document.createElement('div');
        const info = document.createElement('div');
        const name = document.createElement('div');
        const meta = document.createElement('div');
        const badge = document.createElement('span');
        const actions = document.createElement('div');
        const toggle = document.createElement('button');
        const remove = document.createElement('button');

        item.className = 'cron-item';
        info.className = 'cron-info';
        name.className = 'cron-name';
        meta.className = 'cron-meta';
        badge.className = `badge ${job.enabled ? 'badge-success' : 'badge-disabled'}`;
        actions.className = 'cron-actions';
        toggle.className = 'btn btn-secondary btn-sm';
        remove.className = 'btn btn-danger btn-sm';

        name.textContent = String(job.name || '未命名任务');
        meta.textContent = `${String(job.schedule || '未设置计划')} • ${String(job.message || '').slice(0, 50)}...`;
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

        info.append(name, meta);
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
