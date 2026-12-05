(function () {
    const Desk = window.Desk;
    const { h, toast } = Desk.ui;
    const K = Desk.setk;

    function render(box) {
        let active = true;
        const content = h('div.set-stack', h('p.muted.small', '加载中...'));
        box.append(h('div.set-head', h('h3', '网络工具'), K.saveMode('manual')), content);

        async function load() {
            try {
                const state = await Desk.api.get('/api/web-tools');
                if (!active) return;
                draw(state);
            } catch (error) {
                if (active) content.replaceChildren(Desk.ui.errorBox(K.errMsg(error, '加载失败')));
            }
        }

        function draw(state) {
            function configForm(kind) {
                const search = kind === 'search';
                const config = state[kind] || {};
                const providers = (state.providers && state.providers[kind]) || [];
                const current = config.provider || config.effectiveProvider || (search ? 'none' : 'builtin');
                const options = providers.slice();
                if (!options.some(item => item.id === current)) options.unshift({ id: current, displayName: current });
                const select = h('select.select', { 'aria-label': search ? '搜索提供方' : '抓取提供方', dataset: { role: `${kind}-provider` } },
                    ...options.map(item => h('option', { value: item.id }, item.displayName || item.id)));
                select.value = current;
                const fields = h('div.set-form');
                const notice = h('p.muted.small', { role: 'status' }, config.available ? '当前配置可用' : (config.error || '当前配置不可用'));
                const privacy = h('p.notice', { hidden: search || current === 'builtin' }, '目标 URL 将发送给第三方服务。');
                const count = h('input.input', { type: 'number', min: '1', max: '50', value: String(config.maxResults || 5), 'aria-label': '搜索结果数' });
                const publicOnly = h('input', { type: 'checkbox', 'aria-label': '仅允许公网地址' });
                publicOnly.checked = config.allowOnlyPublicUrls !== false;
                const testInput = h('input.input', { type: search ? 'text' : 'url', value: search ? 'GLaDOS' : 'https://example.com', 'aria-label': search ? '测试查询' : '测试地址' });
                const result = h('p.muted.small', { role: 'status', dataset: { role: `${kind}-result` } });
                let inputs = [];
                function updateFields() {
                    const info = options.find(item => item.id === select.value) || {};
                    const secretFields = search && select.value === 'brave'
                        ? [{ name: 'apiKey', label: 'Brave Search API Key', configured: config.apiKeyConfigured }]
                        : (Array.isArray(info.secretFields) ? info.secretFields : []);
                    inputs = secretFields.filter(field => field && field.name).map(field => ({
                        name: field.name,
                        label: field.label || field.name,
                        input: h('input.input', { type: 'password', autocomplete: 'new-password', 'aria-label': field.label || field.name,
                            placeholder: field.configured ? '已配置，留空保持不变' : '未配置' })
                    }));
                    fields.replaceChildren(...inputs.map(item => K.field(item.label, item.input)));
                    privacy.hidden = search || select.value === 'builtin';
                    result.textContent = '';
                }
                select.addEventListener('change', updateFields);
                updateFields();
                const secrets = () => Object.fromEntries(inputs.map(item => [item.name, item.input.value.trim()]).filter(item => item[1]));
                const save = K.btn('保存', async () => {
                    const number = Number(count.value);
                    if (search && (!Number.isInteger(number) || number < 1 || number > 50)) {
                        result.textContent = '搜索结果数必须为 1 至 50 的整数'; return;
                    }
                    save.disabled = true;
                    try {
                        const body = search ? { provider: select.value, maxResults: number, secrets: secrets(), clearApiKey: false }
                            : { provider: select.value, allowOnlyPublicUrls: publicOnly.checked, secrets: secrets() };
                        await Desk.api.put(`/api/web-tools/${kind}`, body);
                        toast('配置已保存', 'success');
                        await load();
                    } catch (error) { result.textContent = K.errMsg(error, '保存失败'); }
                    finally { save.disabled = false; }
                }, 'btn-primary', { dataset: { role: `${kind}-save` } });
                const test = K.btn('测试连接', async () => {
                    const number = Number(count.value);
                    if (search && (!Number.isInteger(number) || number < 1 || number > 50)) {
                        result.textContent = '搜索结果数必须为 1 至 50 的整数'; return;
                    }
                    test.disabled = true;
                    result.textContent = '正在测试...';
                    try {
                        const data = await Desk.api.post('/api/web-tools/test', {
                            category: search ? 'SEARCH' : 'FETCH', provider: select.value,
                            args: search ? { query: testInput.value.trim() || 'GLaDOS', count: number }
                                : { url: testInput.value.trim() || 'https://example.com' }, secrets: secrets()
                        });
                        result.textContent = data.ok ? (search ? `可用，返回 ${data.count ?? (data.results || []).length} 条结果`
                            : `抓取成功，HTTP ${data.status || 200}`) : (data.error || '测试失败');
                    } catch (error) { result.textContent = K.errMsg(error, '测试失败'); }
                    finally { test.disabled = false; }
                }, '', { dataset: { role: `${kind}-test` } });
                return h('section.set-form', h('h3', search ? '联网搜索' : '网页抓取'), notice,
                    K.field('提供方', select), privacy, fields,
                    search ? K.field('结果数', count) : h('label', publicOnly, ' 仅允许访问公网地址'),
                    K.field(search ? '测试查询' : '测试 URL', testInput), result,
                    h('div.set-actions', test, save));
            }

            const network = state.privateNetwork || {};
            const hosts = Array.isArray(network.hosts) ? network.hosts : [];
            const external = h('input', { type: 'checkbox', 'aria-label': '允许内网响应进入外部模型上下文' });
            external.checked = network.allowResponseToExternalModel !== false;
            async function savePrivate(overrides) {
                try {
                    await Desk.api.put('/api/web-tools/private-network', {
                        enabled: network.enabled === true, hosts, cidrs: Array.isArray(network.cidrs) ? network.cidrs : [],
                        allowResponseToExternalModel: external.checked, ...overrides
                    });
                    toast('内网策略已保存', 'success');
                    await load();
                } catch (error) { privateResult.textContent = K.errMsg(error, '保存失败'); }
            }
            const privateResult = h('p.muted.small', { role: 'status' });
            const privateSection = h('section.set-form', h('h3', '内网访问'),
                ...(hosts.length ? hosts.map(host => K.row({ title: host,
                    control: K.btn('撤销', () => savePrivate({ hosts: hosts.filter(item => item !== host) })) })) : [h('p.muted.small', '没有已确认的内网地址')]),
                h('p.muted.small', `网段白名单：${(network.cidrs || []).join(', ') || '未配置'}`),
                h('label', external, ' 允许内网响应进入外部模型上下文'), privateResult,
                h('div.set-actions', K.btn('保存策略', () => savePrivate({}), 'btn-primary')));
            content.replaceChildren(configForm('search'), configForm('fetch'), privateSection,
                ...(state.warnings || []).map(warning => h('p.notice', warning)));
        }
        load();
        return () => { active = false; };
    }
    Desk.renderWebToolsSettings = render;
})();
