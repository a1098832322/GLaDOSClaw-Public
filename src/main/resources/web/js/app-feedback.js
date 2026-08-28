// GLaDOS Web Console - Feedback Module
// 反馈提交到 Java 后端服务

GLaDOSConsole.prototype.loadFeedbackPage = async function () {
    // 环境配置中的地址是唯一来源；旧 localStorage 仅作为升级兼容回退。
    try {
        var configResponse = await this.authFetch('/api/config/agent');
        var config = await configResponse.json();
        this.feedbackServerUrl = (config.feedbackServerUrl || '').trim().replace(/\/+$/, '');
    } catch (e) {
        this.feedbackServerUrl = '';
    }

    // 获取版本号
    try {
        var r = await this.authFetch('/api/feedback/version');
        var v = await r.json();
        document.getElementById('fbVersion').value = v.version || 'unknown';
    } catch (e) {
        document.getElementById('fbVersion').value = 'unknown';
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
    var server = this.fbServer();
    opts = opts || {};
    if (server === window.location.origin) {
        return this.authFetch(path, opts);
    }
    var headers = opts.headers || {};
    if (!headers['Content-Type']) headers['Content-Type'] = 'application/json';
    return fetch(server + path, {
        method: opts.method || 'GET',
        headers: headers,
        body: opts.body
    });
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
    try {
        var path = this.fbServer() === window.location.origin
            ? '/api/feedback'
            : '/api/feedback/all?page=1&size=100';
        var r = await this.fbFetch(path);
        if (!r.ok) throw new Error('HTTP ' + r.status);
        var result = await r.json();
        // 支持 { list: [...], total: N } 或直接数组
        var list = Array.isArray(result) ? result : (result.list || result.data || []);
        var publicList = list.filter(function(f) { return f.isPublic !== false; });
        if (publicList.length === 0) {
            container.innerHTML = '<p style="color:var(--text2);text-align:center;padding:20px;">暂无公开反馈</p>';
        } else {
            container.innerHTML = this.renderFeedbacks(publicList);
        }
    } catch (e) {
        container.innerHTML = '<p style="color:var(--text2);text-align:center;padding:20px;">加载失败，请检查服务器地址</p>';
    }
};

// ====== 我的反馈 ======
GLaDOSConsole.prototype.loadMyFeedback = async function () {
    var container = document.getElementById('fbMyList');
    var reporter = document.getElementById('fbReporter').value.trim()
                || localStorage.getItem('glados_fb_reporter') || '';
    if (!reporter) {
        container.innerHTML = '<p style="color:var(--text2);text-align:center;padding:20px;">'
            + '请先填写反馈人姓名</p>';
        return;
    }
    try {
        var path = this.fbServer() === window.location.origin
            ? '/api/feedback'
            : '/api/feedback/all?page=1&size=500';
        var r = await this.fbFetch(path);
        if (!r.ok) throw new Error('HTTP ' + r.status);
        var result = await r.json();
        var list = Array.isArray(result) ? result : (result.list || result.data || []);
        var myList = list.filter(function(f) { return f.reporter === reporter; });
        if (myList.length === 0) {
            container.innerHTML = '<p style="color:var(--text2);text-align:center;padding:20px;">暂无反馈记录</p>';
        } else {
            container.innerHTML = this.renderFeedbacks(myList);
        }
    } catch (e) {
        container.innerHTML = '<p style="color:var(--text2);text-align:center;padding:20px;">加载失败</p>';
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
        html += '<div class="fb-item" onclick="app.showFeedbackDetail(\'' + self.escapeJs(f.id) + '\')"'
            + ' style="padding:10px 14px;border:1px solid var(--border);border-radius:8px;cursor:pointer;transition:background 0.15s;"'
            + ' onmouseenter="this.style.background=\'var(--bg)\'" onmouseleave="this.style.background=\'\'">'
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
