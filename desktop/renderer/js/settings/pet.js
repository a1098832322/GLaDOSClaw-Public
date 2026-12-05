(function () {
    const Desk = window.Desk;
    const { h, toast } = Desk.ui;
    const K = Desk.setk;

    function formatBytes(value) {
        const bytes = Number(value || 0);
        if (bytes < 1024) return `${bytes} B`;
        if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KiB`;
        return `${(bytes / 1024 / 1024).toFixed(1)} MiB`;
    }

    /**
     * 皮肤缩略图：让用户在启用前就能看到皮肤长什么样。
     *
     * 两种数据形态：
     * - { type: 'image', url }：整张预览图，直接铺满
     * - { type: 'atlas', url, frameWidth, frameHeight, columns, frame }：图集首帧，
     *   用 background-position 裁出单帧（第三方皮肤往往只提供图集，没有专门预览图）
     * 图片加载失败时不显示破图，退回占位块并保留文字信息。
     */

    /** 缩略图边长；CSS 通过 --thumb-size 取同一值，避免两处硬编码不一致。 */
    const SKIN_THUMB_SIZE = 40;

    function skinThumb(preview, label) {
        const box = h('div.set-skin-thumb');
        box.style.setProperty('--thumb-size', `${SKIN_THUMB_SIZE}px`);
        const alt = label ? `${label} 预览图` : '皮肤预览图';
        if (!preview || !preview.url) {
            box.appendChild(h('span.set-skin-thumb-empty', { 'aria-hidden': 'true' }, '—'));
            box.setAttribute('aria-label', `${alt}（无预览）`);
            return box;
        }
        if (preview.type === 'atlas' && preview.frameWidth > 0 && preview.frameHeight > 0) {
            const columns = preview.columns > 0 ? preview.columns : 1;
            const frame = preview.frame >= 0 ? preview.frame : 0;
            const col = frame % columns;
            const row = Math.floor(frame / columns);
            // contain：等比缩放到单帧刚好放得进容器。CSS calc 不能做"长度 ÷ 长度"，
            // 所以 scale 在 JS 算好；background-size 用「整张图集宽度 × scale」，
            // 高度交给 auto 等比跟随，避免把图集压成单帧大小而显示全部帧。
            const scale = SKIN_THUMB_SIZE / Math.max(preview.frameWidth, preview.frameHeight);
            const sheetWidth = preview.frameWidth * columns * scale;
            const cell = h('div.set-skin-thumb-atlas', {
                role: 'img',
                'aria-label': alt,
                title: alt,
            });
            cell.style.setProperty('--atlas-url', `url("${preview.url}")`);
            cell.style.setProperty('--atlas-sheet-w', `${sheetWidth}px`);
            cell.style.setProperty('--atlas-x', `${-col * preview.frameWidth * scale}px`);
            cell.style.setProperty('--atlas-y', `${-row * preview.frameHeight * scale}px`);
            box.appendChild(cell);
            return box;
        }
        const img = h('img', { src: preview.url, alt, title: alt, loading: 'lazy', decoding: 'async' });
        img.addEventListener('error', () => {
            img.remove();
            box.appendChild(h('span.set-skin-thumb-empty', { 'aria-hidden': 'true' }, '—'));
        });
        box.appendChild(img);
        return box;
    }

    function render(box) {
        const holder = h('div.set-stack');
        box.append(K.title('桌宠', '默认组件已内置，开关和组件切换立即生效；导入、卸载等操作按按钮确认。', 'mixed'), holder);
        let state = null;
        let disposed = false;
        let lastRender = '';
        let statusNode = null;
        const perform = async (operation, success) => {
            try {
                const result = await operation();
                if (result?.ok === false) toast(result.error?.message || '操作失败', 'error', 5000);
                else if (!result?.canceled && success) toast(success, 'success', 1800);
                await load();
                return result;
            } catch (error) { toast(error.message || '操作失败', 'error', 5000); return { ok: false }; }
        };
        const redraw = () => {
            if (disposed) return;
            state = state || { preferences: {}, installed: { engines: [], skins: [], actionPacks: [], active: {} }, snapshot: {} };
            const p = state.preferences || {};
            const installed = state.installed || {};
            // 签名用于跳过无变化的重绘。必须包含 engineMode——Shimeji 的皮肤列表
// 在 engineMode.skins 里（不在 installed.skins），漏掉会导致导入/删除皮肤后
// 界面不刷新（状态变了但签名没变，redraw 直接 return）。
            const signature = JSON.stringify([p, installed, state.overrides, state.runtimeSkin, state.engineMode]);
            if (statusNode) statusNode.textContent = state.snapshot?.label || (p.desiredEnabled ? '准备中' : '已关闭');
            if (signature === lastRender) return;
            lastRender = signature;
            holder.replaceChildren();
            const desktop = !!(window.glaDOS && window.glaDOS.platform && window.glaDOS.platform !== 'web');
            if (!desktop) {
                holder.appendChild(K.group(h('p.muted', '此功能仅桌面版可用。')));
                return;
            }
            const status = h('span.set-value', state.snapshot?.label || (p.desiredEnabled ? '准备中' : '已关闭'));
            statusNode = status;
            const toggle = K.sw(p.desiredEnabled && p.visible !== false, async (value, input) => {
                input.disabled = true;
                const result = await window.glaDOS.setPetPreferences(value
                    ? { desiredEnabled: true, visible: true }
                    : { desiredEnabled: false, visible: false }).catch((e) => ({ ok: false, error: { message: e.message } }));
                input.disabled = false;
                if (!result || result.ok === false) { input.checked = !value; toast(result?.error?.message || '桌宠设置失败', 'error', 5000); }
                await load();
            }, { 'aria-label': '显示桌宠' });
            holder.appendChild(K.group(K.row({ title: '显示桌宠', desc: '显示桌宠会自动启用功能；关闭后会隐藏并停止桌宠。', control: toggle }), K.row({ title: '运行状态', desc: '状态来自当前绑定会话的受认证快照。', control: status })));

            // ---- 桌宠引擎档位：轻量级（内置精灵）/ 重量级（Shimeji 独立进程） ----
            const engineMode = state.engineMode || { mode: p.mode || 'light', heavy: p.heavy || {}, shimeji: { state: 'stopped' }, engineInstalled: false, skins: [], javaAvailable: false };
            const mode = engineMode.mode || 'light';
            const heavy = engineMode.heavy || {};
            const shimejiState = engineMode.shimeji?.state || 'stopped';
            const stateLabel = { stopped: '未运行', starting: '启动中', running: '运行中', crashed: '已崩溃' }[shimejiState] || shimejiState;
            const modeSeg = K.segmented([{ value: 'light', label: '轻量级' }, { value: 'heavy', label: '重量级' }], mode, async (value) => {
                if (value === mode) return;
                if (value === 'heavy' && (!engineMode.engineInstalled || !(engineMode.skins || []).length)) {
                    toast('重量级桌宠需要引擎与至少一个皮肤，请先在下方「重量级资源」中导入', 'warning', 5000);
                    // segmented 会先切选中态再回调；这里立刻还原，避免界面临时显示成已切换
                    modeSeg.setValue(mode);
                    return;
                }
                await perform(() => window.glaDOS.setPetPreferences({ mode: value }), value === 'heavy' ? '已切换到重量级桌宠' : '已切换到轻量级桌宠');
            }, { 'aria-label': '桌宠引擎档位' });
            // 双引擎（轻量级 / 重量级 Shimeji）是 beta.10 之后新增的档位，打 BETA 标记。
            holder.appendChild(K.groupTitle('引擎档位', null, { beta: '「引擎档位（轻量级 / 重量级）」为测试版功能' }));
            holder.appendChild(K.group(
                K.row({ title: '引擎', desc: '轻量级使用内置精灵引擎；重量级接入 Shimeji，支持自主行为与物理。两档互不影响。', control: modeSeg }),
                K.row({ title: '重量级状态', desc: mode === 'heavy' ? 'Shimeji 以独立进程运行，随 GLaDOS 一同退出。' : '切换到重量级后可用。', control: h('span.set-value', mode === 'heavy' ? stateLabel : '未启用') })));

            // ---- 重量级资源：引擎（jar+conf）与皮肤（img/<角色>）分开管理 ----
            // 只在重量级档位显示：切到轻量级时用户看不到无关的 Shimeji 配置。
            const isWin = window.glaDOS.platform === 'win32';
            const importBtn = (label, action, primary) => (isWin
                ? h('div.set-actions',
                    K.btn('导入 ZIP', () => perform(() => action('file'), '已导入'), primary ? 'btn-primary' : 'btn-ghost'),
                    K.btn('导入目录', () => perform(() => action('directory'), '已导入'), 'btn-ghost'))
                : K.btn(label, () => perform(() => action(), '已导入'), primary ? 'btn-primary' : 'btn-ghost'));

            if (mode === 'heavy') {
            holder.appendChild(K.groupTitle('重量级资源', null, { beta: '「重量级资源（Shimeji 引擎 / 皮肤）」为测试版功能' }));

            // 引擎行
            const engineRow = engineMode.engineInstalled
                ? K.row({
                    title: '引擎',
                    desc: `Shimeji ${engineMode.engine?.version || ''}（${engineMode.engine?.source === 'builtin' ? '内置' : '手动导入'}）已就绪。导入新引擎不会影响已装皮肤。`,
                    control: h('div.set-actions',
                        importBtn('更新', (m) => window.glaDOS.importShimejiEngine(m)),
                        K.btn('卸载引擎', async () => {
                            const confirmed = await Desk.ui.confirm({
                                title: '卸载 Shimeji 引擎',
                                message: '将删除 shimeji.jar 与 conf/，保留已安装的皮肤。引擎卸载后重量级桌宠不可用。',
                                confirmLabel: '卸载',
                                danger: true,
                            });
                            if (confirmed) await perform(() => window.glaDOS.removeShimejiEngine(), '引擎已卸载');
                        }, 'btn-ghost')),
                })
                : K.row({
                    title: '引擎未安装',
                    desc: '导入 shimeji.jar 与 conf/ 目录（约 28MB）。需使用含 GLaDOS 控制桥的构建产物。',
                    control: importBtn('导入', (m) => window.glaDOS.importShimejiEngine(m), true),
                });

            // 皮肤行
            const skins = Array.isArray(engineMode.skins) ? engineMode.skins : [];
            const skinRows = [];
            skinRows.push(K.row({
                title: '重量级皮肤',
                desc: skins.length
                    ? `已安装：${skins.map((s) => s.displayName || s.folder).join('、')}`
                    : '导入角色图片目录（内含 shime1.png 等）。皮肤可与任意 Shimeji 引擎搭配。',
                control: importBtn('导入', (m) => window.glaDOS.importShimejiSkin(m), !engineMode.engineInstalled),
            }));
            for (const skin of skins) {
                const active = (heavy.role || '') === skin.folder;
                skinRows.push(K.row({
                    title: skin.displayName || skin.folder,
                    desc: `${skin.source === 'builtin' ? '内置' : '手动导入'}${active ? ' · 当前使用' : ''}`,
                    leading: skinThumb(skin.previewUrl ? { type: 'image', url: skin.previewUrl } : null, skin.displayName || skin.folder),
                    control: h('div.set-actions',
                        active ? h('span.set-value', '使用中') : K.btn('使用', async () => {
                            await perform(() => window.glaDOS.setPetPreferences({ heavy: { role: skin.folder } }), `已切换到 ${skin.displayName || skin.folder}`);
                        }, 'btn-ghost'),
                        K.btn('删除', async () => {
                            const confirmed = await Desk.ui.confirm({
                                title: '删除皮肤',
                                message: `将删除皮肤「${skin.displayName || skin.folder}」的图片文件。`,
                                confirmLabel: '删除',
                                danger: true,
                            });
                            if (confirmed) await perform(() => window.glaDOS.removeShimejiSkin(skin.folder), '皮肤已删除');
                        }, 'btn-ghost')),
                }));
            }
            const javaRow = engineMode.javaAvailable
                ? null
                : K.row({ title: '缺少 Java 运行时', desc: '重量级桌宠需要 Java 17。请安装 JDK 17 或设置 JAVA_HOME。' });
            holder.appendChild(K.group(...[engineRow, ...skinRows, javaRow].filter(Boolean)));
            }

            if (mode === 'heavy') {
                const behaviorSelect = h('select.select', { 'aria-label': '行为模式' },
                    h('option', { value: 'auto' }, '自动（跟随任务状态）'),
                    h('option', { value: 'calm' }, '平静'),
                    h('option', { value: 'mischievous' }, '调皮'),
                    h('option', { value: 'professional' }, '专业'));
                behaviorSelect.value = heavy.behavior || 'auto';
                behaviorSelect.addEventListener('change', async () => { await perform(() => window.glaDOS.setPetPreferences({ heavy: { behavior: behaviorSelect.value } }), '行为模式已保存'); });
                const diagnostics = [
                    engineMode.engineInstalled ? '' : '未安装引擎',
                    engineMode.skins?.length ? '' : '未安装皮肤',
                    engineMode.javaAvailable ? '' : '未找到 Java 运行时',
                ].filter(Boolean).join(' · ');
                holder.appendChild(K.group(
                    K.row({ title: '行为模式', desc: '自动模式会把任务状态映射为桌宠行为。', control: behaviorSelect }),
                    K.row({ title: '状态桥', desc: '把任务进行中、等待审批、失败等状态推送给 Shimeji。', control: K.sw(heavy.bridgeEnabled !== false, async (value) => { await perform(() => window.glaDOS.setPetPreferences({ heavy: { bridgeEnabled: value } }), value ? '状态桥已开启' : '状态桥已关闭'); }, { 'aria-label': '状态桥' }) }),
                    K.row({ title: '崩溃自动重启', desc: 'Shimeji 意外退出时自动拉起（10 秒内最多 3 次）。', control: K.sw(heavy.autoRestart !== false, async (value) => { await perform(() => window.glaDOS.setPetPreferences({ heavy: { autoRestart: value } }), value ? '已开启自动重启' : '已关闭自动重启'); }, { 'aria-label': '崩溃自动重启' }) }),
                    K.row({ title: '重启桌宠', desc: diagnostics || '资源与运行时均可用。', control: K.btn('立即重启', async () => { await perform(() => window.glaDOS.restartHeavyPet(), '重量级桌宠已重启'); }, 'btn-ghost', { disabled: !engineMode.engineInstalled || !(engineMode.skins || []).length || !engineMode.javaAvailable }) })));
            }

            const section = (title, kind, records) => {
                const label = kind === 'engine' ? '引擎' : kind === 'skin' ? '皮肤' : '动作包';
                holder.appendChild(K.groupTitle(title));
                const importControl = window.glaDOS.platform === 'win32'
                    ? h('div.set-actions',
                        K.btn('导入 ZIP', () => perform(() => window.glaDOS.pickPetImport(kind, 'file'), `${label}已安装`), 'btn-primary'),
                        K.btn('导入目录', () => perform(() => window.glaDOS.pickPetImport(kind, 'directory'), `${label}已安装`), 'btn-ghost'))
                    : K.btn('导入', () => perform(() => window.glaDOS.pickPetImport(kind), `${label}已安装`), 'btn-primary');
                const rows = [K.row({ title: `导入${label}`, desc: '选择组件目录或 ZIP 文件。', control: importControl })];
                if (!records.length) rows.push(K.row({ title: `暂无已安装${label}` }));
                records.forEach((record) => {
                    const active = kind !== 'action-pack' && installed.active?.[kind] === record.id && installed.active?.[`${kind}Version`] === record.version;
                    const meta = [record.id, record.version, record.source === 'builtin' ? '内置' : '本地未验证', formatBytes(record.size), kind !== 'engine' ? `适配引擎版本：${record.engineRange || record.manifest?.engineRange || '未声明'}` : '', active ? '当前使用' : '', kind === 'action-pack' ? (record.enabled ? '已启用' : '已停用') : '', record.compatibilityError || ''].filter(Boolean).join(' · ');
                    const args = { kind, id: record.id, version: record.version };
                    const actions = [];
                    if (kind === 'action-pack') actions.push(K.sw(record.enabled, async (enabled, input) => {
                        const result = await perform(() => window.glaDOS.setPetActionPackEnabled({ ...args, enabled }), enabled ? '动作包已启用' : '动作包已停用');
                        if (result?.ok === false) input.checked = !enabled;
                    }, { 'aria-label': `启用动作包 ${record.displayName || record.id}`, disabled: !record.enabled && !!record.compatibilityError }));
                    else actions.push(K.btn(active ? '使用中' : '使用', () => perform(() => window.glaDOS.activatePetPackage(args), `${label}已切换`), active ? 'btn-ghost' : 'btn-primary', { disabled: active }));
                    if (record.source !== 'builtin') actions.push(K.btn('卸载', async () => {
                        if (await Desk.ui.confirm({ title: `卸载${label}`, message: `确定卸载「${record.displayName || record.id}」${record.version}？`, confirmLabel: '卸载', danger: true })) await perform(() => window.glaDOS.removePetPackage(args), `${label}已卸载`);
                    }, 'btn-ghost', { disabled: active }));
                    rows.push(K.row({ title: record.displayName || record.id, desc: meta, leading: kind === 'skin' ? skinThumb(record.preview, record.displayName || record.id) : null, control: h('div.set-actions', ...actions) }));
                });
                holder.appendChild(K.group(...rows));
            };
            if (mode !== 'heavy') {
            section('渲染引擎', 'engine', installed.engines || []);
            section('皮肤包', 'skin', installed.skins || []);
            section('动作包', 'action-pack', installed.actionPacks || []);
            holder.appendChild(h('p.muted.small', `内置组件占用 ${formatBytes(installed.builtinSize)}`));
            }

            holder.appendChild(K.groupTitle('交互'));
            const scale = h('input', { type: 'range', min: '0.5', max: '2', step: '0.1', value: String(p.scale || 1), 'aria-label': '桌宠缩放' });
            const scaleValue = h('output.set-scale-value', { 'aria-label': '当前桌宠缩放' }, `${Number(scale.value).toFixed(1)}x`);
            const scaleControl = h('div.set-scale-control', scale, scaleValue);
            scale.addEventListener('input', () => { scaleValue.textContent = `${Number(scale.value).toFixed(1)}x`; });
            scale.addEventListener('change', async () => { const result = await window.glaDOS.setPetPreferences({ scale: Number(scale.value) }); if (result?.ok === false) toast(result.error?.message || '保存失败', 'error'); await load(); });
            // 缩放在重量级下无效：它只作用于轻量级 petWindow 的渲染层
            // （renderer/pet-shell/pet.js 的 pixelEngine），Shimeji 角色尺寸
            // 由皮肤图集决定，conf 里也没有缩放项。
            if (mode !== 'heavy') holder.appendChild(K.group(K.row({ title: '桌宠缩放', desc: '范围0.5到2.0。', control: scaleControl })));
            // 「置顶」在重量级下仍有效，但作用对象不是角色：Shimeji 角色窗口在
            // Mascot.java 里硬编码 setAlwaysOnTop(true)，不可配置；此项实际影响
            // 的是 GLaDOS 自己的对话窗与审批窗，所以文案按档位区分，避免误导。
            holder.appendChild(K.group(
                K.row({ title: '置顶', desc: mode === 'heavy' ? '对话窗口保持最前，但不主动抢焦点；角色窗口由 Shimeji 自身固定置顶。' : '角色窗口默认置顶，但不主动抢焦点。', control: K.sw(p.alwaysOnTop !== false, async (value) => { await window.glaDOS.setPetPreferences({ alwaysOnTop: value }); await load(); }, { 'aria-label': '桌宠置顶' }) }),
            ));
            // 回复气泡：轻量级挂在 petWindow 上；重量级用桥上报的角色坐标，
            // 定位到角色上方（bubblePosition 按档位取坐标源），两档都有效。
            // 减少动态效果仅轻量级渲染层使用，重量级隐藏。
            holder.appendChild(K.group(
                K.row({ title: '回复气泡', desc: '在角色附近短暂显示回复，完整内容保留在对话窗口。', control: K.sw(p.replyBubbles !== false, async (value) => { await window.glaDOS.setPetPreferences({ replyBubbles: value }); await load(); }, { 'aria-label': '回复气泡' }) }),
            ));
            if (mode !== 'heavy') holder.appendChild(K.group(
                K.row({ title: '减少动态效果', desc: '保留状态文字和对话，仅降低动画调度。', control: K.sw(p.reduceMotion === 'on', async (value) => { await window.glaDOS.setPetPreferences({ reduceMotion: value ? 'on' : 'off' }); await load(); }, { 'aria-label': '减少动态效果' }) })));

            // 「动作」分区是轻量级 sprite2d 专属：皮肤显示名、动作预览、事件动作映射
            // 都依赖轻量级皮肤 manifest；重量级用 Shimeji 自己的行为树，这些项无处生效。
            if (mode !== 'heavy') {
            holder.appendChild(K.groupTitle('动作'));
            const skin = (installed.skins || []).find((item) => item.id === installed.active?.skin && item.version === installed.active?.skinVersion);
            const overrides = state.overrides || {};
            if (skin) {
                const name = h('input.input', { type: 'text', maxlength: '80', value: overrides.displayName || skin.displayName || skin.id, 'aria-label': '桌宠显示名' });
                name.addEventListener('change', async () => { await window.glaDOS.setPetOverrides({ skinId: skin.id, patch: { displayName: name.value } }); await load(); });
                holder.appendChild(K.groupTitle('皮肤'));
                holder.appendChild(K.group(K.row({ title: '显示名', desc: '只修改本设备显示，不改变皮肤内部ID。', control: name })));
            }
            if (!skin?.manifest?.actions) holder.appendChild(K.group(h('p.muted.small', '安装皮肤后可管理动作。')));
            else {
                const rows = Object.entries(skin.manifest.actions).map(([action, definition]) => {
                    const control = K.btn('预览', () => perform(() => window.glaDOS.playPetAction(action)), 'btn-ghost', { title: `预览动作 ${action}` });
                    return K.row({ title: overrides.aliases?.[action] || action, desc: `${definition.loop ? '循环' : '单次'} · ${definition.frames.length} 帧`, control });
                });
                for (const action of state.runtimeSkin?.actions || []) rows.push(K.row({ title: action.name, desc: `${action.packName || action.packId} · ${action.loop ? '循环' : '单次'} · ${action.frames} 帧`, control: K.btn('预览', () => perform(() => window.glaDOS.playPetAction(action.key)), 'btn-ghost', { title: `预览动作 ${action.name}` }) }));
                holder.appendChild(K.group(...rows));
                const labels = { idle: '待机', running: '任务进行中', waiting: '等待处理', approval: '等待审批', question: '等待回答', thinking: '思考', tool: '使用工具', collaborating: '协作', responding: '回复中', media: '生成媒体', retrying: '重试或切换模型', interrupted: '响应中断', review: '完成', failed: '失败', dragged: '拖动', locked: '未登录', disconnected: '断线' };
                const choices = [...Object.keys(skin.manifest.actions).map((key) => ({ key, label: `皮肤 · ${key}` })), ...(state.runtimeSkin?.actions || []).map((action) => ({ key: action.key, label: `${action.packName || action.packId} · ${action.name}` }))];
                holder.appendChild(K.groupTitle('事件动作映射'));
                holder.appendChild(K.group(...Object.entries(labels).map(([semantic, label]) => {
                    const value = overrides.semanticMappings?.[semantic] || '';
                    const select = h('select.select', { 'aria-label': `${label}动作` }, h('option', { value: '' }, '使用默认映射'), ...choices.map((choice) => h('option', { value: choice.key }, choice.label)));
                    if (value && !choices.some((choice) => choice.key === value)) select.appendChild(h('option', { value }, '动作不可用（恢复默认）'));
                    select.value = value;
                    select.addEventListener('change', () => perform(() => window.glaDOS.setPetOverrides({ skinId: skin.id, patch: { semanticMappings: { [semantic]: select.value || null } } }), '动作映射已保存'));
                    return K.row({ title: label, control: select });
                })));
            }

            holder.appendChild(K.groupTitle('操作'));
            holder.appendChild(K.group(
                K.row({ title: '恢复位置', desc: '将桌宠窗口移动回当前显示器的安全位置。', control: K.btn('恢复位置', async () => { await window.glaDOS.resetPetPosition(); toast('位置已恢复', 'success', 1500); }) }),
                K.row({ title: '打开快捷对话', desc: '与桌宠绑定会话互通；审批可在独立窗口处理。', control: K.btn('打开对话', () => window.glaDOS.openPetChat(), 'btn-primary') }),
            ));
            }
        };
        const load = async () => { try { state = await window.glaDOS.getPetState(); redraw(); } catch (error) { toast('读取桌宠状态失败：' + error.message, 'error', 5000); } };
        load();
        const off = window.glaDOS.onPetChanged ? window.glaDOS.onPetChanged((next) => { state = next; redraw(); }) : () => {};
        return () => { disposed = true; off(); };
    }

    Desk.settings.register({ id: 'pet', title: '桌宠', icon: 'bot', order: 75, render });
})();
