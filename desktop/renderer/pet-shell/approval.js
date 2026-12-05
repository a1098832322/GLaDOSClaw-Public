(function () {
    const bridge = window.petApproval;
    const details = document.getElementById('details'), actions = document.getElementById('actions');
    const requests = document.getElementById('requests'), error = document.getElementById('error');
    let state = { approvals: [] }, selected = '';
    const labels = { FILE_READ: '读取文件', FILE_WRITE: '写入文件', FILE_EDIT: '编辑文件', DIRECTORY_LIST: '查看目录', PROCESS_EXECUTION: '运行命令', NETWORK_REQUEST: '访问网络' };
    const risks = { SAFE: '低风险', NORMAL: '一般风险', HIGH: '高风险', CRITICAL: '严重风险', UNKNOWN: '风险待确认' };
    const text = (v) => Array.isArray(v) ? v.map((x) => typeof x === 'object' ? JSON.stringify(x) : x).join('\n') : String(v ?? '');
    function field(label, value, code) {
        if (!value || (Array.isArray(value) && !value.length)) return;
        const section = document.createElement('section'); section.className = 'field';
        const name = document.createElement('strong'); name.textContent = label;
        const content = document.createElement(code ? 'pre' : 'div'); content.className = 'value'; content.textContent = text(value);
        section.append(name, content); details.append(section);
    }
    function render(next) {
        state = next || state;
        const list = state.approvals || [];
        if (!list.some((item) => item.id === selected)) selected = list[0]?.id || '';
        document.getElementById('count').textContent = list.length ? `${list.length} 项待处理` : '';
        requests.replaceChildren(); details.replaceChildren(); actions.replaceChildren();
        if (list.length > 1) list.forEach((item, index) => {
            const button = document.createElement('button'); button.textContent = `审批 ${index + 1}`;
            button.setAttribute('aria-pressed', String(item.id === selected));
            button.addEventListener('click', () => { selected = item.id; error.textContent = ''; render(); }); requests.append(button);
        });
        const item = list.find((entry) => entry.id === selected);
        if (!item) { details.textContent = '当前没有待处理的审批'; return; }
        field('操作', labels[item.operationKind] || item.permission || item.action || '受限操作');
        field('风险', risks[item.risk] || item.risk || '风险待确认');
        field('命令', item.command, true); field('工作目录', item.workingDirectory);
        field('原因', item.reasonDetail || item.justification || '请求执行受限操作，请确认后继续。');
        field('影响资源', item.canonicalPaths); field('网络目标', item.networkTargets);
        field('需要的能力', item.requiredCapabilities); field('不会授予', item.wouldNotGrant);
        field('命中规则', (item.matchedRules || []).map((rule) => rule.ruleName || rule.ruleId || JSON.stringify(rule)));
        field('安全审计', item.auditAi?.summary || item.auditAi?.decision);
        field('有效期', item.expiresAt ? new Date(item.expiresAt).toLocaleString('zh-CN', { hour12: false }) : '');
        field(item.fullDiffAvailable ? '变更预览（可能不完整）' : '变更预览', item.inlineDiff, true);
        if (item.fullDiffAvailable) {
            const full = document.createElement('button'); full.textContent = '查看完整变更';
            full.addEventListener('click', async () => {
                full.disabled = true;
                try {
                    const result = await bridge.diff(item.id);
                    if (!result?.ok) throw new Error(result?.error?.message || '读取失败');
                    field('完整变更', result.content || '（无内容）', true); full.remove();
                } catch (err) { error.textContent = err.message; full.disabled = false; }
            });
            details.append(full);
        }
        function button(label, approved, scope, cls) {
            const el = document.createElement('button'); el.textContent = label; el.className = cls || ''; el.disabled = Boolean(state.busy);
            el.addEventListener('click', async () => {
                error.textContent = ''; actions.querySelectorAll('button').forEach((b) => { b.disabled = true; });
                try {
                    const result = await bridge.resolve({ id: item.id, approved, scope, policyVersion: item.policyVersion });
                    if (!result?.ok) { error.textContent = result?.error?.message || '审批处理失败'; render(); }
                } catch (err) { error.textContent = err.message || '审批处理失败'; render(); }
            }); actions.append(el);
        }
        button('仅允许一次', true, 'ONCE', 'primary');
        if (item.turnScopeAllowed === true) button('本轮允许', true, 'TURN_DELEGATED');
        if (item.sessionScopeAllowed !== false) button('允许当前会话', true, 'SESSION');
        button('拒绝', false, 'ONCE', 'danger');
    }
    bridge.onState(render);
    bridge.state().then(render).catch(() => { error.textContent = '无法获取审批状态'; });
})();
