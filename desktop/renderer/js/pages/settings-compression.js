(function () {
    const Desk = window.Desk;
    const { h } = Desk.ui;
    const Settings = Desk.setk;

    const INTENSITIES = [
        { value: 'CONCISE', label: '\u7b80\u6d01', desc: '\u4f18\u5148\u8282\u7701 Token\uff0c\u53ea\u4fdd\u7559\u5173\u952e\u7ed3\u8bba\u548c\u5f85\u529e\u3002' },
        { value: 'BALANCED', label: '\u5e73\u8861', desc: '\u5728\u4e0a\u4e0b\u6587\u5b8c\u6574\u5ea6\u548c Token \u6d88\u8017\u4e4b\u95f4\u53d6\u5e73\u8861\u3002' },
        { value: 'DETAILED', label: '\u8be6\u7ec6', desc: '\u4fdd\u7559\u66f4\u591a\u80cc\u666f\u3001\u7ea6\u675f\u3001\u51b3\u7b56\u548c\u672a\u5b8c\u6210\u4e8b\u9879\u3002' },
    ];

    function render(container) {
        const state = { alive: true, saving: false, config: {} };
        const holder = h('div.set-stack', Desk.ui.loading('\u6b63\u5728\u8bfb\u53d6\u5bf9\u8bdd\u538b\u7f29\u8bbe\u7f6e\u2026'));
        container.append(
            Settings.title('\u5bf9\u8bdd\u538b\u7f29', '\u7ba1\u7406\u81ea\u52a8\u538b\u7f29\u89e6\u53d1\u6761\u4ef6\uff0c\u4ee5\u53ca\u6458\u8981\u7684\u8be6\u7ec6\u7a0b\u5ea6\uff1b\u4fee\u6539\u540e\u7acb\u5373\u4fdd\u5b58\u3002', 'auto'),
            holder,
        );

        function value(name, fallback) {
            return state.config[name] === undefined || state.config[name] === null ? fallback : state.config[name];
        }

        function setDisabled(controls, disabled) {
            controls.forEach((control) => { control.disabled = disabled; });
        }

        async function save(patch) {
            if (state.saving) return;
            state.saving = true;
            try {
                await Desk.api.put('/api/config/agent', patch);
                Desk.ui.toast('\u5bf9\u8bdd\u538b\u7f29\u8bbe\u7f6e\u5df2\u4fdd\u5b58', 'success', 1800);
                await load();
            } catch (err) {
                Desk.ui.toast('\u4fdd\u5b58\u5931\u8d25\uff1a' + Settings.errMsg(err), 'error', 5000);
                await load();
            } finally {
                state.saving = false;
            }
        }

        function draw() {
            if (!state.alive) return;
            const enabled = value('compressionEnabled', true) !== false;
            const toggle = Settings.sw(enabled, (checked) => save({ compressionEnabled: checked }), { 'aria-label': '\u81ea\u52a8\u538b\u7f29\u5bf9\u8bdd' });
            const economy = Settings.sw(value('teamEconomyMode', true) !== false, (checked) => save({ teamEconomyMode: checked }), { 'aria-label': '\u56e2\u961f\u7701 Token \u6a21\u5f0f' });
            const retain = h('input.input.set-num', { type: 'number', min: '1', max: '10000', value: String(value('compressRetainCount', 40)), 'aria-label': '\u538b\u7f29\u540e\u4fdd\u7559\u6d88\u606f\u6570' });
            const percentage = h('input.input.set-num', { type: 'number', min: '1', max: '95', value: String(value('compressTokenPercentage', 60)), 'aria-label': 'Token \u5360\u6bd4\u9608\u503c' });
            const intensity = h('select.select.set-compression-intensity', { 'aria-label': '\u5bf9\u8bdd\u538b\u7f29\u5f3a\u5ea6' });
            INTENSITIES.forEach((item) => intensity.appendChild(h('option', { value: item.value, selected: item.value === value('compressIntensity', 'BALANCED') }, `${item.label}\uff1a${item.desc}`)));
            [
                [retain, 'compressRetainCount'],
                [percentage, 'compressTokenPercentage'],
            ].forEach(([control, name]) => control.addEventListener('change', () => save({ [name]: Number(control.value) })));
            intensity.addEventListener('change', () => save({ compressIntensity: intensity.value }));
            setDisabled([retain, percentage, intensity], !enabled);
            holder.replaceChildren(Settings.group(
                Settings.row({ title: '\u81ea\u52a8\u538b\u7f29\u5bf9\u8bdd', desc: '\u8fbe\u5230\u6d88\u606f\u6570\u6216 Token \u5360\u6bd4\u9608\u503c\u65f6\uff0c\u81ea\u52a8\u6574\u7406\u8f83\u65e9\u7684\u5bf9\u8bdd\u4e0a\u4e0b\u6587\u3002', control: toggle }),
                Settings.row({ title: '\u56e2\u961f\u7701 Token \u6a21\u5f0f', desc: '\u4f7f\u7528\u7f13\u5b58\u4f18\u5316\u7684 Prompt \u7ed3\u6784\uff0c\u9002\u5408\u9ad8\u9891\u534f\u4f5c\u3002', control: economy }),
                Settings.row({ title: '\u5bf9\u8bdd\u538b\u7f29\u5f3a\u5ea6', desc: '\u63a7\u5236\u81ea\u52a8\u538b\u7f29\u6458\u8981\u7684\u8be6\u7ec6\u7a0b\u5ea6\u3002\u5f3a\u5ea6\u8d8a\u9ad8\uff0c\u6458\u8981\u8d8a\u5b8c\u6574\uff0c\u4f46\u4f1a\u5360\u7528\u66f4\u591a Token\u3002', control: intensity }),
                Settings.row({ title: '\u538b\u7f29\u540e\u4fdd\u7559\u6d88\u606f\u6570', desc: '\u538b\u7f29\u540e\u4fdd\u7559\u6700\u8fd1\u7684\u6d88\u606f\u6761\u6570\u3002\u6570\u503c\u8d8a\u5927\uff0c\u4e0a\u4e0b\u6587\u8d8a\u5b8c\u6574\u3002', control: retain }),
                Settings.row({ title: 'Token \u5360\u6bd4\u9608\u503c\uff08%\uff09', desc: '\u5386\u53f2 Token \u8fbe\u5230\u6a21\u578b\u4e0a\u4e0b\u6587\u7a97\u53e3\u6b64\u6bd4\u4f8b\u540e\u89e6\u53d1\u81ea\u52a8\u538b\u7f29\u68c0\u67e5\u3002', control: percentage }),
            ));
        }

        async function load() {
            try {
                state.config = await Desk.api.get('/api/config/agent');
                draw();
            } catch (err) {
                holder.replaceChildren(Desk.ui.errorBox('\u52a0\u8f7d\u5931\u8d25\uff1a' + Settings.errMsg(err)), Settings.btn('\u91cd\u8bd5', load));
            }
        }

        load();
        return () => { state.alive = false; };
    }

    Desk.settings.register({ id: 'compression', title: '\u5bf9\u8bdd\u538b\u7f29', icon: 'refresh', order: 65, render });
})();
