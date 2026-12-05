// 文件 → 知识库的导入入口。工作空间树与 Agent 活动的文件行共用这一份菜单，
// 两处呈现的库清单必须一致，否则同一次操作在两边会给出不同的可选项。
//
// 菜单刻意把两类库分开写：个人知识库（本机 BM25 索引，零成本）在前，
// 向量知识库单独一组并标注"会调用向量化模型"。只写"导入知识库"会让用户
// 以为两者等价——一边是本地建索引，一边要花 embedding 调用。
(function () {
    const Desk = window.Desk;
    const { toast } = Desk.ui;
    const API = '/api/knowledge-base';
    const DOC_EXT = /\.(md|markdown|txt)$/i;
    const CACHE_MS = 15000;

    // 列表缓存：右键菜单必须即时出现，不能等两次网络往返。页面挂载时 warm() 一次。
    let cache = null, loading = null, busy = false;

    const isLocal = (base) => (base.backend === 'vector' ? 'vector' : 'local') === 'local';

    async function load() {
        if (cache && Date.now() - cache.at < CACHE_MS) return cache;
        if (!loading) {
            loading = Promise.all([Desk.api.get(API + '/bases'), Desk.api.get(API + '/status')])
                .then(([bases, status]) => {
                    cache = { bases: Array.isArray(bases) ? bases : [], status: status || {}, at: Date.now() };
                    return cache;
                })
                .finally(() => { loading = null; });
        }
        return loading;
    }

    /** 页面挂载时预热；失败静默，等真正用菜单时再提示。 */
    function warm() { return load().catch(() => null); }
    function invalidate() { cache = null; }

    /**
     * 本地库的默认来源范围：没有就建一个并复用。
     * scopeId 参与 documentId，每次换新的会让同一文件重复入库、丢掉"内容未变化"，
     * 所以这里与知识库页的拖放导入共用同一个约定（「导入的文档」）。
     */
    async function scopeFor(kbId) {
        const path = API + '/bases/' + encodeURIComponent(kbId) + '/scopes';
        const result = await Desk.api.get(path);
        const existing = (result && result.scopes ? result.scopes : [])[0];
        if (existing) return existing.scopeId;
        const created = await Desk.api.post(path, { name: '导入的文档' });
        return created.scopeId;
    }

    function titleOf(path) {
        const name = String(path || '').split(/[\\/]/).pop() || '';
        const stripped = name.replace(DOC_EXT, '');
        return stripped || name || '未命名文档';
    }

    /** 单文件写入：读正文 → 拿来源范围 → 调受控来源入库。返回可直接 toast 的结论。 */
    async function submit(base, path, read) {
        const source = await read();
        const text = typeof source === 'string' ? source : source && source.text;
        const relativePath = (source && source.relativePath) || String(path || '');
        if (!text || !String(text).trim()) throw new Error('文件内容为空，无法导入');
        const scopeId = await scopeFor(base.kbId);
        const result = await Desk.api.post(API + '/bases/' + encodeURIComponent(base.kbId) + '/ingest', {
            title: titleOf(relativePath || path), text,
            source: { kind: 'browser_file', scopeId, relativePath },
        });
        if (result && result.status === 'skipped_unchanged') {
            return { text: `「${base.kbId}」里已有相同内容，未重复导入`, type: 'info' };
        }
        if (result && (result.success === false || result.status === 'partial')) {
            return { text: result.message || `「${base.kbId}」只写入了一部分，建议到知识库页做一致性检查`, type: 'warning' };
        }
        return { text: `已存入「${base.kbId}」`, type: 'success' };
    }

    async function pick(base, path, read) {
        if (busy) { toast('上一个文件还在导入，请稍候', 'info'); return; }
        busy = true;
        // 先给一句"开始了"：向量库入库要逐个分段调 embedding，几秒内没有反馈会让人重复点。
        toast(`正在存入「${base.kbId}」…`, 'info', 2400);
        try {
            const message = await submit(base, path, read);
            toast(message.text, message.type, message.type === 'warning' ? 6000 : 2600);
        } catch (err) {
            const conflict = err && err.status === 409;
            toast(conflict
                ? (err.message || '同一路径下的文档内容已变化；到知识库页确认替换后再试')
                : (err && err.message ? err.message : '导入失败'), 'error', 6000);
        } finally { busy = false; invalidate(); }
    }

    /**
     * 菜单项（同步）：调用方先 await warm()，这里只拼装。
     * 没有缓存时给一条禁用的"加载中"，菜单本身仍然打得开。
     */
    function items({ path, read } = {}) {
        const supported = DOC_EXT.test(String(path || ''));
        const out = [];
        if (!cache) {
            out.push({ label: '知识库列表加载中…', disabled: true });
            return out;
        }
        const local = cache.bases.filter(isLocal);
        const vector = cache.bases.filter((base) => !isLocal(base));

        out.push({ head: '个人知识库 · 本机索引，不消耗模型额度', beta: true });
        if (!local.length) {
            out.push({ label: '还没有个人知识库', disabled: true });
            out.push({ label: '去知识库页新建…', onClick: () => Desk.nav('knowledge') });
        } else {
            local.forEach((base) => out.push({
                label: `「${base.kbId}」`,
                sub: base.documentCount == null ? '' : `${base.documentCount} 个文件`,
                disabled: !supported,
                onClick: () => pick(base, path, read),
            }));
        }

        if (vector.length) {
            const ready = !!(cache.status && cache.status.vectorReady);
            out.push({ sep: true });
            out.push({ head: ready ? '向量知识库 · 会调用向量化模型' : '向量知识库 · 尚未配置，暂不可用', beta: true });
            vector.forEach((base) => out.push({
                label: `「${base.kbId}」`,
                sub: ready ? '语义检索' : '需先配置',
                disabled: !supported || !ready,
                onClick: () => pick(base, path, read),
            }));
        }

        if (!supported) {
            out.push({ sep: true });
            out.push({ label: '只支持 Markdown / TXT 文件', disabled: true });
        }
        return out;
    }

    Desk.kb = { warm, items, invalidate, scopeFor, titleOf, DOC_EXT };
})();
