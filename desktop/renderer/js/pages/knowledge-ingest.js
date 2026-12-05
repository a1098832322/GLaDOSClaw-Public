// 文件入库队列：复用 2.6.x 的来源身份协议；同名文件变更必须显式确认替换。
(function () {
    const Desk = window.Desk;
    const LIMIT = 900 * 1024;
    const labels = { waiting: '待入库', reading: '读取中', running: '入库中', created: '已入库', skipped_unchanged: '内容未变化', conflict: '需要确认替换', partial: '部分完成，需一致性检查', failed: '失败', skipped: '已跳过' };
    function create({ kbId, scopeId, notify = () => {} }) {
        const items = [];
        let running = false;
        let paused = false;
        let stopped = false;
        let disposed = false;
        let nextId = 0;
        function emit() { if (!disposed) notify(); }
        function add(files) {
            if (running || disposed) return;
            for (const file of files) {
                const path = (file.webkitRelativePath || file.name).replace(/\\/g, '/');
                if (items.some((item) => item.path === path)) continue;
                const item = { id: ++nextId, file, path, name: file.name, status: 'waiting', message: '', chunks: 0, mode: 'append' };
                if (!/\.(md|markdown|txt)$/i.test(file.name)) { item.status = 'skipped'; item.message = '仅支持 UTF-8 的 .md、.markdown、.txt 文件'; }
                else if (file.size > LIMIT) { item.status = 'skipped'; item.message = '文件超过 900 KB'; }
                else if (file.size === 0) { item.status = 'skipped'; item.message = '空文件'; }
                items.push(item);
            }
            emit();
        }
        async function run() {
            if (running || disposed) return;
            const activeScope = scopeId();
            if (!activeScope) throw new Error('请先选择或创建来源范围');
            running = true; paused = false; stopped = false; emit();
            try {
                for (const item of items) {
                    if (disposed || paused || stopped) break;
                    if (item.status !== 'waiting') continue;
                    try {
                        item.scopeId = item.scopeId || activeScope;
                        item.status = 'reading'; item.message = ''; emit();
                        const text = new TextDecoder('utf-8', { fatal: true }).decode(await item.file.arrayBuffer());
                        if (disposed || stopped) { item.status = 'waiting'; break; }
                        if (!text.trim() || text.includes('\0')) throw new Error('文件为空或不是有效文本');
                        const payload = { title: item.name, text, source: { kind: 'browser_file', scopeId: item.scopeId, relativePath: item.path }, mode: item.mode };
                        if (new TextEncoder().encode(JSON.stringify(payload)).length > 1024 * 1024) throw new Error('编码后请求超过 1 MB，请拆分文件');
                        item.status = 'running'; emit();
                        const result = await Desk.api.post('/api/knowledge-base/bases/' + encodeURIComponent(kbId) + '/ingest', payload);
                        item.chunks = result.chunks || 0;
                        item.status = result.status === 'partial' || result.success === false ? 'partial' : result.status === 'skipped_unchanged' ? 'skipped_unchanged' : 'created';
                        item.message = result.message || '';
                    } catch (err) {
                        item.status = err.status === 409 ? 'conflict' : 'failed'; item.message = Desk.setk.errMsg(err, '入库失败');
                        if ([401, 403, 429, 503].includes(err.status) || err.network) paused = true;
                    }
                    emit();
                }
            } finally { running = false; emit(); }
        }
        return {
            items, add, run,
            running: () => running, paused: () => paused,
            pause() { paused = true; emit(); },
            stop() { stopped = true; paused = false; emit(); },
            retry() { if (running) return; items.filter((i) => i.status === 'failed').forEach((i) => { i.status = 'waiting'; }); emit(); },
            replace(item) { if (running) return; item.mode = 'replace'; item.status = 'waiting'; emit(); },
            dispose() { disposed = true; stopped = true; items.forEach((i) => { i.file = null; }); },
        };
    }
    Desk.kbIngest = { create, labels };
})();
