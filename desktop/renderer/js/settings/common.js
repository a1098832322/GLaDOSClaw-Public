// 设置子项公共工具（Desk.setk）：标题、分组、行、开关、权限探测、错误文案。仅供 js/settings/*.js 使用。
(function () {
    const Desk = window.Desk;
    const { h } = Desk.ui;

    /** 子项标题：h2 + 一行说明 + 统一保存方式提示 */
    function saveMode(mode, detail) {
        const labels = { auto: '修改后自动保存', manual: '填写完成后点击保存', mixed: '按配置类型保存' };
        return h('span.set-save-mode', { dataset: { mode: mode || 'auto' }, title: detail || '' }, labels[mode] || mode || '');
    }

    function title(text, desc, mode) {
        return h('div.set-head', h('h2', text), desc ? h('p.muted.small', desc) : null, mode ? saveMode(mode) : null);
    }

    function groupTitle(text, extra, opts = {}) {
        // opts.beta：beta.10 之后新增的分组打 BETA 标记（传字符串可自定义提示文案）。
        const title = h('span', text);
        if (opts.beta) {
            Desk.ui.markBeta(title, { title: typeof opts.beta === 'string' ? opts.beta : `「${text}」为测试版功能` });
        }
        return h('div.set-group-title', title, extra || null);
    }

    function group(...rows) {
        return h('div.set-group', ...rows);
    }

    /** 设置行：左侧标题+说明，右侧控件 */
    function row({ title: t, desc, control, id, leading }) {
        return h('div.set-row', { dataset: id ? { row: id } : undefined },
            leading || null,
            h('div.set-row-main', h('div.set-row-title', t), desc ? h('div.set-row-desc', desc) : null),
            control ? h('div.set-row-control', control) : null);
    }

    /** 开关；onchange(checked, input) 可返回 false 表示被拒绝（调用方自行回滚 input.checked） */
    function sw(checked, onchange, attrs) {
        const input = h('input', Object.assign({ type: 'checkbox' }, attrs || {}));
        input.checked = !!checked;
        if (onchange) input.addEventListener('change', () => onchange(input.checked, input));
        return h('label.switch', input, h('span.track'));
    }

    /** 分段选择（复用 base.css 的 .tabs）：options=[{value,label}] */
    function segmented(options, value, onpick, attrs) {
        const box = h('div.tabs', Object.assign({ role: 'tablist' }, attrs || {}));
        const buttons = options.map((o) => {
            const b = h('button.tab', { type: 'button', role: 'tab', dataset: { value: o.value }, 'aria-selected': o.value === value ? 'true' : 'false', onclick: () => {
                set(o.value);
                if (onpick) onpick(o.value);
            } }, o.label);
            box.appendChild(b);
            return b;
        });
        function set(v) { buttons.forEach((b) => b.setAttribute('aria-selected', b.dataset.value === v ? 'true' : 'false')); }
        box.setValue = set;
        return box;
    }

    function errMsg(err, fallback) {
        if (err && err.status === 403) return '没有权限执行此操作（需要管理员授权）';
        if (err && err.status === 401) return '登录已过期，请重新登录';
        return (err && err.message) || fallback || '操作失败';
    }

    function btn(label, onclick, cls, attrs) {
        return h('button.btn' + (cls ? '.' + cls.split(' ').join('.') : ''), Object.assign({ type: 'button', onclick }, attrs || {}), label);
    }

    /** 统一的本地文件选择控件；保留原生 input 供系统选文件和自动化测试使用。 */
    function filePicker({ label = '选择文件', accept, multiple = false, directory = false, ariaLabel, onChange } = {}) {
        const input = h('input.file-picker-input', {
            type: 'file', accept, multiple: multiple || null, webkitdirectory: directory || null,
            'aria-label': ariaLabel || label,
        });
        const name = h('span.file-picker-name.muted.small', '尚未选择文件');
        const button = h('button.btn.file-picker-button', {
            type: 'button',
            onclick: () => input.click(),
        }, h('span', { html: Desk.icon('upload') }), h('span', label));
        input.addEventListener('change', () => {
            const files = Array.from(input.files || []);
            name.textContent = files.length === 0 ? '尚未选择文件'
                : files.length === 1 ? files[0].name : `已选择 ${files.length} 个文件`;
            if (onChange) onChange(files, input);
        });
        return { node: h('div.file-picker', button, name, input), input, button, name };
    }

    /** 折叠区（高级项） */
    function details(summary, ...children) {
        return h('details.set-details', h('summary', summary), h('div.set-details-body', ...children));
    }

    /** 表单字段：label + 控件 + 可选提示 */
    function field(label, control, hint) {
        return h('div.field', h('label', label), control, hint ? h('div.field-hint', hint) : null);
    }

    /**
     * 权限探测：以 /api/team/config 为准（后端 OperatorAuthorization 的同一判定数据来源）。
     * 返回 { readable, teamEnabled, role, has(scope), config }；认证未启用 / 团队未启用 → 所有 scope 放行。
     */
    async function perms() {
        let cfg = null;
        let readable = true;
        try {
            cfg = await Desk.api.get('/api/team/config');
        } catch (e) {
            if (e.status === 403) readable = false;
            else if (e.status !== 404) readable = true;
        }
        const auth = Desk.state.auth || {};
        const teamEnabled = !!(cfg && cfg.enabled && cfg.users && cfg.users.length);
        const role = auth.role || '';
        const roleDef = cfg && cfg.roles && role ? cfg.roles[role] : null;
        const has = (scope) => {
            if (auth.authEnabled === false) return true;
            if (!cfg) return !readable ? false : true;
            if (!teamEnabled) return true;
            // 团队模式下角色以登录返回为准；缺失时按 config 里默认角色兜底，最终以后端 403 为准
            const r = roleDef || (cfg.roles && cfg.roles[cfg.defaultRole]);
            return !!(r && Array.isArray(r.scopes) && r.scopes.includes(scope));
        };
        return { readable, teamEnabled, role, has, config: cfg };
    }

    function isMac() { return (window.glaDOS && window.glaDOS.platform) === 'darwin'; }

    Desk.setk = { title, saveMode, groupTitle, group, row, sw, segmented, errMsg, btn, filePicker, details, field, perms, isMac };
})();
