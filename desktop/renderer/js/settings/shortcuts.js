// 设置 · 快捷键：全局唤起快捷键（D8，默认 CommandOrControl+Shift+G）录制 + 应用内快捷键只读列表。
// 录制：按下含至少一个修饰键的组合即保存；Esc 取消；保存走 Desk.prefs.set({shortcut})，
// 被占用/无效时主进程返回 errors.shortcut 且旧键保持有效。
(function () {
    const Desk = window.Desk;
    const { h, toast } = Desk.ui;
    const K = Desk.setk;
    const DEFAULT_ACCEL = 'CommandOrControl+Shift+G';

    // KeyboardEvent.code → Electron accelerator 主键
    const CODE_MAP = {
        Space: 'Space', Enter: 'Return', NumpadEnter: 'Return', Tab: 'Tab', Backspace: 'Backspace', Delete: 'Delete', Insert: 'Insert',
        ArrowUp: 'Up', ArrowDown: 'Down', ArrowLeft: 'Left', ArrowRight: 'Right', Home: 'Home', End: 'End', PageUp: 'PageUp', PageDown: 'PageDown',
        Minus: '-', Equal: '=', BracketLeft: '[', BracketRight: ']', Backslash: '\\', Semicolon: ';', Quote: "'", Comma: ',', Period: '.', Slash: '/', Backquote: '`',
    };
    const MODIFIER_CODES = /^(Control|Shift|Alt|Meta|OS|AltGraph)(Left|Right)?$/;

    function mainKey(e) {
        const c = e.code || '';
        if (MODIFIER_CODES.test(c) || MODIFIER_CODES.test(e.key || '')) return null;
        let m;
        if ((m = /^Key([A-Z])$/.exec(c))) return m[1];
        if ((m = /^Digit([0-9])$/.exec(c))) return m[1];
        if (/^F([1-9]|1[0-9]|2[0-4])$/.test(c)) return c;
        return CODE_MAP[c] || null;
    }

    /** 事件 → { mods:[...], key } ；mods 用 Electron 名称。macOS：⌘→CommandOrControl，⌃→Control；其他：Ctrl→CommandOrControl，Win→Super */
    function modsOf(e, mac) {
        const mods = [];
        if (mac) { if (e.metaKey) mods.push('CommandOrControl'); if (e.ctrlKey) mods.push('Control'); }
        else { if (e.ctrlKey) mods.push('CommandOrControl'); if (e.metaKey) mods.push('Super'); }
        if (e.altKey) mods.push('Alt');
        if (e.shiftKey) mods.push('Shift');
        return mods;
    }

    function toAccelerator(mods, key) { return [...mods, key].join('+'); }

    /** accelerator → 展示片段数组 */
    function pretty(accel, mac) {
        if (!accel) return [];
        const sym = mac
            ? { CommandOrControl: '⌘', CmdOrCtrl: '⌘', Command: '⌘', Cmd: '⌘', Control: '⌃', Ctrl: '⌃', Alt: '⌥', Option: '⌥', Shift: '⇧', Super: '⌘', Meta: '⌘' }
            : { CommandOrControl: 'Ctrl', CmdOrCtrl: 'Ctrl', Command: 'Win', Cmd: 'Win', Control: 'Ctrl', Ctrl: 'Ctrl', Alt: 'Alt', Option: 'Alt', Shift: 'Shift', Super: 'Win', Meta: 'Win' };
        return accel.split('+').map((p) => sym[p] || (p.startsWith('num') ? '小键盘' + p.slice(3) : p));
    }

    function kbds(parts, mac) {
        return h('span.set-kbds', ...parts.map((p) => h('kbd', p)));
    }

    function render(box) {
        const mac = K.isMac();
        const holder = h('div.set-stack');
        box.append(K.title('快捷键', '全局快捷键可在任何应用中唤起 GLaDOS 窗口；录制完成后立即保存。', 'auto'), holder);
        let recording = false;
        let stopRecord = null;

        function draw() {
            holder.innerHTML = '';
            const accel = (Desk.prefs.get() || {}).shortcut || DEFAULT_ACCEL;
            const err = h('div.set-inline-err', { hidden: true, role: 'alert', dataset: { role: 'shortcut-err' } });
            const live = h('div.set-kbd-live.muted.small', { dataset: { role: 'shortcut-live' } });
            const status = h('span.small.muted', { dataset: { role: 'shortcut-status' } });
            const recBtn = h('button.btn.set-kbd-rec', { type: 'button', dataset: { role: 'shortcut-record' }, 'aria-label': '录制新的快捷键' });

            function showCurrent() {
                recBtn.classList.remove('recording');
                recBtn.replaceChildren(kbds(pretty(accel, mac), mac), h('span.set-kbd-hint.muted.small', '点击修改'));
                live.textContent = '';
            }
            showCurrent();

            // 实际生效状态来自主进程（可能因被其他应用占用而未生效）
            window.glaDOS.getPrefs().then((r) => {
                const active = r.shortcutActive;
                status.textContent = active ? '已生效' : '当前未生效（可能被其他应用占用），请换一个组合';
                status.className = 'small ' + (active ? 'set-ok' : 'set-bad');
            }).catch(() => {});

            async function commit(next) {
                err.hidden = true;
                let r;
                try { r = await Desk.prefs.set({ shortcut: next }); }
                catch (e) { err.textContent = '保存失败：' + K.errMsg(e); err.hidden = false; return; }
                if (r.errors && r.errors.shortcut) {
                    err.textContent = `「${pretty(next, mac).join(' + ')}」无法使用：${r.errors.shortcut}。原快捷键保持有效。`;
                    err.hidden = false;
                    toast(r.errors.shortcut, 'error', 5000);
                    draw();
                    // draw() 会清掉错误；重新显示
                    const e2 = holder.querySelector('[data-role="shortcut-err"]');
                    if (e2) { e2.textContent = err.textContent; e2.hidden = false; }
                    return;
                }
                toast(`快捷键已更新为 ${pretty(next, mac).join(' + ')}`, 'success');
                draw();
            }

            function begin() {
                if (recording) return;
                recording = true;
                err.hidden = true;
                recBtn.classList.add('recording');
                recBtn.replaceChildren(h('span.set-kbd-prompt', '请按下新的组合键…'), h('span.set-kbd-hint.muted.small', 'Esc 取消'));
                live.textContent = '需包含至少一个修饰键（如 ' + (mac ? '⌘ ⌃ ⌥ ⇧' : 'Ctrl Alt Shift') + '）加一个普通键。';
                const onKey = (e) => {
                    e.preventDefault();
                    e.stopPropagation();
                    if (e.type === 'keyup') return;
                    if (e.key === 'Escape' && !e.ctrlKey && !e.metaKey && !e.altKey && !e.shiftKey) { end(); showCurrent(); return; }
                    const mods = modsOf(e, mac);
                    const key = mainKey(e);
                    if (!key) { live.textContent = mods.length ? '已按下 ' + pretty(mods.join('+'), mac).join(' + ') + '，请再按一个普通键' : '需包含至少一个修饰键'; return; }
                    if (!mods.length) { live.textContent = '快捷键必须包含至少一个修饰键'; return; }
                    end();
                    commit(toAccelerator(mods, key));
                };
                const onBlur = () => { end(); showCurrent(); };
                function end() {
                    recording = false;
                    window.removeEventListener('keydown', onKey, true);
                    window.removeEventListener('keyup', onKey, true);
                    window.removeEventListener('blur', onBlur);
                    stopRecord = null;
                }
                stopRecord = end;
                window.addEventListener('keydown', onKey, true);
                window.addEventListener('keyup', onKey, true);
                window.addEventListener('blur', onBlur);
            }
            recBtn.addEventListener('click', begin);

            holder.appendChild(K.group(
                K.row({ id: 'global-shortcut', title: '唤起窗口', desc: '在任何应用中按下即可显示 / 隐藏 GLaDOS。', control: recBtn }),
                h('div.set-row.set-row-sub', h('div.set-row-main', live, status, err),
                    accel === DEFAULT_ACCEL ? null : K.btn('恢复默认', () => commit(DEFAULT_ACCEL), 'btn-sm', { dataset: { role: 'shortcut-reset' } })),
            ));

            holder.appendChild(K.groupTitle('应用内'));
            const cmd = mac ? '⌘' : 'Ctrl';
            const shift = mac ? '⇧' : 'Shift';
            holder.appendChild(K.group(
                K.row({ title: '打开使用助手', desc: '在 GLaDOS 窗口内快速打开端内助手。', control: kbds([cmd, shift, 'A'], mac) }),
            ));
            // 编号必须与主导航展示顺序一致（Desk.navPages），否则列表与左侧菜单会"反着排"。
            holder.appendChild(K.group(...Desk.navPages().map((p, i) => K.row({
                title: '切换到「' + p.title + '」', control: kbds([cmd, String(i + 1)], mac),
            }))));
        }

        draw();
        return () => { if (stopRecord) stopRecord(); };
    }

    Desk.shortcutUtil = { mainKey, modsOf, toAccelerator, pretty };
    Desk.settings.register({ id: 'shortcuts', title: '快捷键', icon: 'keyboard', order: 80, render });
})();
