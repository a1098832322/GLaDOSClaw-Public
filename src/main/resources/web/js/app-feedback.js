// GLaDOS Web Console - Feedback Module
// 反馈提交到 Java 后端服务

GLaDOSConsole.prototype.loadFeedbackPage = async function () {
    // 环境配置中的地址是唯一来源；旧 localStorage 仅作为升级兼容回退。
    try {
        var configResponse = await this.guardedRequest('feedback:config', '/api/config/agent');
        if (!configResponse) return;
        var config = await configResponse.json();
        this.feedbackServerUrl = (config.feedbackServerUrl || '').trim().replace(/\/+$/, '');
    } catch (e) {
        this.feedbackServerUrl = '';
    }
    // 是否代发到远程反馈服务器（与后端代理条件一致：配置了非本机/非回环地址时后端才代发）
    this.feedbackRemote = !!this.feedbackServerUrl
        && !/^https?:\/\/(?:localhost|127\.0\.0\.1|\[?::1\]?)(?:[:/]|$)/i.test(this.feedbackServerUrl);

    // 获取版本号
    try {
        var r = await this.guardedRequest('feedback:version', '/api/feedback/version');
        if (!r) return;
        var v = await r.json();
        document.getElementById('fbVersion').value = v.version || '未知';
    } catch (e) {
        document.getElementById('fbVersion').value = '未知';
    }

    document.getElementById('fbSubmitBtn').onclick = () => this.submitFeedback();

    // 监听反馈人输入，自动加载我的反馈
    document.getElementById('fbReporter').addEventListener('blur', () => {
        var reporter = document.getElementById('fbReporter').value.trim();
        if (reporter) localStorage.setItem('glados_fb_reporter', reporter);
        this.loadMyFeedback();
    });
    // 恢复上次的反馈人
    var saved = localStorage.getItem('glados_fb_reporter') || '';
    if (saved) document.getElementById('fbReporter').value = saved;

    this.loadPublicFeedback();
    this.loadMyFeedback();
};

GLaDOSConsole.prototype.fbServer = function () {
    return (this.feedbackServerUrl || localStorage.getItem('glados_fb_server') || window.location.origin).replace(/\/+$/, '');
};

GLaDOSConsole.prototype.fbFetch = function (path, opts) {
    // 反馈请求统一走同源接口；配置了远程反馈服务器地址时由后端代发（代理）。
    // 浏览器 CSP (connect-src 'self') 禁止前端直接跨域请求远端反馈服务器。
    return this.authFetch(path, opts);
};

// ====== 提交反馈 ======
GLaDOSConsole.prototype.submitFeedback = async function () {
    var server = this.fbServer();
    if (!server) { this.showToast('请先配置反馈服务器地址', 'warning'); return; }
    var title = document.getElementById('fbTitle').value.trim();
    var content = document.getElementById('fbContent').value.trim();
    var version = document.getElementById('fbVersion').value;
    var reporter = document.getElementById('fbReporter').value.trim();
    var isPublic = document.getElementById('fbPublic').checked;

    if (!title || !content || !reporter) {
        this.showToast('请填写标题、内容和反馈人', 'warning'); return;
    }
    localStorage.setItem('glados_fb_reporter', reporter);

    try {
        var r = await this.fbFetch('/api/feedback', {
            method: 'POST',
            body: JSON.stringify({
                title: title, content: content, version: version,
                reporter: reporter, isPublic: isPublic
            })
        });
        var d = await r.json();
        if (r.ok) {
            this.showToast('反馈提交成功！' + (d.id ? 'ID: ' + d.id : ''), 'success');
            document.getElementById('fbTitle').value = '';
            document.getElementById('fbContent').value = '';
            this.loadPublicFeedback();
            this.loadMyFeedback();
        } else {
            this.showToast(d.message || d.error || '提交失败', 'error');
        }
    } catch (e) {
        this.showToast('提交失败: ' + e.message, 'error');
    }
};

// ====== 公开反馈 ======
GLaDOSConsole.prototype.loadPublicFeedback = async function () {
    var container = document.getElementById('fbPublicList');
    this.renderListLoading(container);
    try {
        var path = this.feedbackRemote
            ? '/api/feedback/all?page=1&size=100'
            : '/api/feedback';
        var r = await this.fbFetch(path);
        if (!r.ok) {
            this.handleListLoadFailure(container, this.getHttpState(r), { detail: await this.getResponseErrorMessage(r, '公开反馈加载失败'), onRetry: () => this.loadPublicFeedback() });
            return;
        }
        var result = await r.json();
        // 支持 { list: [...], total: N } 或直接数组
        var list = Array.isArray(result) ? result : (result.list || result.data || []);
        var publicList = list.filter(function(f) { return f.isPublic !== false; });
        if (publicList.length === 0) {
            this.markListDataLoaded(container);
            this.renderDataState(container, 'empty', { emptyTitle: '暂无公开反馈', emptyDetail: '公开反馈会显示在这里。' });
        } else {
            container.innerHTML = this.renderFeedbacks(publicList);
            this.markListDataLoaded(container);
        }
    } catch (e) {
        this.handleListLoadFailure(container, 'error', { detail: e.message || '公开反馈加载失败', onRetry: () => this.loadPublicFeedback() });
    }
};

// ====== 我的反馈 ======
GLaDOSConsole.prototype.loadMyFeedback = async function () {
    var container = document.getElementById('fbMyList');
    var reporter = document.getElementById('fbReporter').value.trim()
                || localStorage.getItem('glados_fb_reporter') || '';
    if (!reporter) {
        this.renderDataState(container, 'empty', { emptyTitle: '尚未填写反馈人', emptyDetail: '填写反馈人姓名后可追踪自己的反馈。' });
        return;
    }
    this.renderListLoading(container);
    try {
        var path = this.feedbackRemote
            ? '/api/feedback/all?page=1&size=500'
            : '/api/feedback';
        var r = await this.fbFetch(path);
        if (!r.ok) {
            this.handleListLoadFailure(container, this.getHttpState(r), { detail: await this.getResponseErrorMessage(r, '我的反馈加载失败'), onRetry: () => this.loadMyFeedback() });
            return;
        }
        var result = await r.json();
        var list = Array.isArray(result) ? result : (result.list || result.data || []);
        var myList = list.filter(function(f) { return f.reporter === reporter; });
        if (myList.length === 0) {
            this.markListDataLoaded(container);
            this.renderDataState(container, 'empty', { emptyTitle: '暂无反馈记录', emptyDetail: '提交反馈后，处理进度会显示在这里。' });
        } else {
            container.innerHTML = this.renderFeedbacks(myList);
            this.markListDataLoaded(container);
        }
    } catch (e) {
        this.handleListLoadFailure(container, 'error', { detail: e.message || '我的反馈加载失败', onRetry: () => this.loadMyFeedback() });
    }
};

// ====== 渲染反馈列表 ======
GLaDOSConsole.prototype.renderFeedbacks = function (list) {
    list.sort(function(a,b){ return (b.createdAt||0) - (a.createdAt||0); });
    var html = '<div style="display:flex;flex-direction:column;gap:8px;">';
    var self = this;
    list.forEach(function(f){
        var badge = f.status === 'completed' ? '<span class="badge-state badge-enabled">已完成</span>'
            : f.status === 'replied' ? '<span class="badge-state badge-loaded">已回复</span>'
            : '<span class="badge-state badge-disabled">处理中</span>';
        var replyCount = f.replies ? f.replies.length : 0;
        html += '<div class="fb-item" ' + self.actionAttributes('showFeedbackDetail', [f.id])
            + ' style="padding:10px 14px;border:1px solid var(--border);border-radius:8px;cursor:pointer;transition:background 0.15s;"'
            + '>'
            + '<div style="display:flex;justify-content:space-between;align-items:center;">'
            + '<strong style="font-size:14px;">' + self.escapeHtml(f.title) + '</strong>' + badge
            + '</div>'
            + '<div style="font-size:12px;color:var(--text2);margin-top:4px;">'
            + self.escapeHtml(f.reporter) + ' · ' + self.fmt(f.createdAt)
            + (replyCount > 0 ? ' · 💬 ' + replyCount + ' 条回复' : '')
            + '</div></div>';
    });
    html += '</div>';
    return html;
};

// ====== 详情弹窗 ======
GLaDOSConsole.prototype.showFeedbackDetail = function (id) {
    var self = this;
    this.fbFetch('/api/feedback/' + encodeURIComponent(id))
        .then(function(r){ return r.json(); })
        .then(function(f){
            var body = '<div style="font-size:13px;">';
            body += '<p><strong>标题:</strong> ' + self.escapeHtml(f.title) + '</p>';
            body += '<p><strong>内容:</strong></p><pre style="background:var(--bg);padding:10px;border-radius:6px;white-space:pre-wrap;font-size:13px;">' + self.escapeHtml(f.content) + '</pre>';
            body += '<p><strong>反馈人:</strong> ' + self.escapeHtml(f.reporter) + ' · ' + self.fmt(f.createdAt) + ' · v' + self.escapeHtml(f.version||'') + '</p>';
            body += '<p><strong>状态:</strong> ' + (f.status||'open') + '</p>';
            if (f.replies && f.replies.length > 0) {
                body += '<p><strong>管理员回复:</strong></p>';
                f.replies.forEach(function(rp){
                    body += '<div style="background:var(--bg);padding:8px 12px;border-radius:6px;margin-bottom:6px;">'
                        + '<strong>' + self.escapeHtml(rp.author) + '</strong> '
                        + '<span style="color:var(--text2);font-size:11px;">' + self.fmt(rp.createdAt) + '</span>'
                        + '<p style="margin:4px 0 0;white-space:pre-wrap;">' + self.escapeHtml(rp.content) + '</p>'
                        + '</div>';
                });
            }
            body += '</div>';
            document.getElementById('fbDetailTitle').textContent = '反馈详情 #' + f.id;
            document.getElementById('fbDetailBody').innerHTML = body;
            document.getElementById('fbDetailModal').classList.add('active');
        }).catch(function(){
            app.showToast('加载失败', 'error');
        });
};

GLaDOSConsole.prototype.fmt = function (ts) {
    if (!ts) return '-';
    var d = new Date(ts);
    function p(n){ return n<10?'0'+n:''+n; }
    return d.getFullYear()+'-'+p(d.getMonth()+1)+'-'+p(d.getDate())+' '+p(d.getHours())+':'+p(d.getMinutes());
};

GLaDOSConsole.prototype.escapeJs = function (s) {
    return (s||'').replace(/\\/g,'\\\\').replace(/'/g,"\\'");
};
