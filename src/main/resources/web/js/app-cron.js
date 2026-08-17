// GLaDOS Web Console - Cron Module

GLaDOSConsole.prototype.loadCronJobs = async function () {
        document.getElementById('addCronBtn').onclick = () => this.showAddCronModal();
        document.getElementById('refreshCronBtn').onclick = () => this.loadCronJobs();
        try {
            const response = await this.authFetch('/api/cron');
            const jobs = await response.json();
            
            const list = document.getElementById('cronList');
            if (jobs.length === 0) {
                list.innerHTML = '<p class="empty-state">未配置定时任务</p>';
                return;
            }
            
            list.innerHTML = jobs.map(job => `
                <div class="cron-item">
                    <div class="cron-info">
                        <div class="cron-name">${job.name}</div>
                        <div class="cron-meta">${job.schedule} • ${job.message.substring(0, 50)}...</div>
                    </div>
                    <span class="badge ${job.enabled ? 'badge-success' : 'badge-disabled'}">${job.enabled ? '已启用' : '已禁用'}</span>
                    <div class="cron-actions">
                        <button class="btn btn-secondary btn-sm" onclick="app.toggleCronJob('${job.id}', ${!job.enabled})">${job.enabled ? '禁用' : '启用'}</button>
                        <button class="btn btn-danger btn-sm" onclick="app.deleteCronJob('${job.id}')">删除</button>
                    </div>
                </div>
            `).join('');
        } catch (error) {
            console.error('Failed to load cron jobs:', error);
        }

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
                <input class="form-control" id="cronChannel" placeholder="例如：dingtalk, telegram（留空使用默认通道）">
            </div>
            <div class="form-group">
                <label>目标 / 聊天 ID（可选）</label>
                <input class="form-control" id="cronTo" placeholder="目标聊天 ID（留空使用通道默认值）">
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
            await this.authFetch('/api/cron', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(data)
            });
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
        await this.authFetch(`/api/cron/${id}/enable`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ enabled })
        });
        this.loadCronJobs();
};

GLaDOSConsole.prototype.deleteCronJob = async function (id) {
        if (!confirm('确定要删除此任务吗？')) return;
        await this.authFetch(`/api/cron/${id}`, { method: 'POST' });
        this.loadCronJobs();
};

