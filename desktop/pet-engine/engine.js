(function () {
    const FRAME_MS = 16;
    let canvas = null;
    let context = null;
    let safeAssets = null;
    let skin = null;
    let presentation = { snapshot: { presentation: 'idle' }, scale: 1, reduceMotion: 'system' };
    let currentAction = 'idle';
    let frameIndex = 0;
    let actionStarted = 0;
    let raf = 0;
    const images = new Map();

    function reduced() { return presentation.reduceMotion === 'on' || (presentation.reduceMotion === 'system' && matchMedia('(prefers-reduced-motion: reduce)').matches); }
    function actionForSemantic(semantic) {
        const mapping = skin?.mappings || {};
        let action = mapping[semantic] || mapping.idle || 'idle';
        const seen = new Set();
        while (skin?.actions?.[action] && !seen.has(action)) {
            seen.add(action);
            if (skin.actions[action].frames?.length) return action;
            action = skin.actions[action].fallback || 'idle';
        }
        return 'idle';
    }
    function imageFor(atlas) {
        const key = atlas.file;
        if (images.has(key)) return images.get(key);
        const image = new Image();
        image.src = safeAssets.request(key);
        images.set(key, image);
        return image;
    }
    function draw(timestamp) {
        if (!canvas || !context || !skin) return;
        const action = skin.actions[currentAction] || skin.actions.idle;
        if (!action) return;
        const atlas = skin.atlases[action.atlas];
        const image = imageFor(atlas);
        const durations = action.durationsMs || [900];
        const elapsed = Math.max(0, timestamp - actionStarted);
        if (!reduced() && elapsed >= durations[frameIndex]) {
            let remaining = elapsed;
            frameIndex = 0;
            while (remaining >= durations[frameIndex] && frameIndex < action.frames.length - 1) { remaining -= durations[frameIndex]; frameIndex += 1; }
            if (frameIndex === action.frames.length - 1 && remaining >= durations[frameIndex]) {
                if (action.loop) { actionStarted = timestamp; frameIndex = 0; } else { frameIndex = action.frames.length - 1; }
            }
        }
        context.clearRect(0, 0, canvas.width, canvas.height);
        if (image.complete && image.naturalWidth) {
            const frame = action.frames[frameIndex] || 0;
            const col = frame % atlas.columns;
            const row = Math.floor(frame / atlas.columns);
            const scale = Math.min(canvas.width / atlas.frameWidth, canvas.height / atlas.frameHeight) * (presentation.scale || 1);
            const width = atlas.frameWidth * scale;
            const height = atlas.frameHeight * scale;
            const dx = (canvas.width - width) / 2;
            const dy = canvas.height - height;
            context.save();
            if (action.mirror) { context.translate(canvas.width, 0); context.scale(-1, 1); }
            context.drawImage(image, col * atlas.frameWidth, row * atlas.frameHeight, atlas.frameWidth, atlas.frameHeight, dx, dy, width, height);
            context.restore();
        }
        if (!reduced() && (action.loop || frameIndex < action.frames.length - 1)) raf = requestAnimationFrame(draw);
    }
    function schedule() { cancelAnimationFrame(raf); actionStarted = performance.now(); frameIndex = 0; raf = requestAnimationFrame(draw); }
    window.petEngine = {
        handshake() { return { engineId: 'glados-sprite2d', engineVersion: '1.0.0', bridgeVersion: '1.0.0', capabilities: ['sprite2d', 'reduced-motion'] }; },
        mount(container, assets, initial) { canvas = container.querySelector('canvas'); context = canvas && canvas.getContext('2d'); safeAssets = assets; skin = initial.skin; currentAction = actionForSemantic('idle'); schedule(); },
        setPresentation(next) { presentation = { ...presentation, ...next }; const desired = actionForSemantic(presentation.snapshot?.presentation || 'idle'); if (desired !== currentAction) { currentAction = desired; schedule(); } else if (reduced()) draw(performance.now()); },
        play(actionId) { if (skin?.actions?.[actionId]) { currentAction = actionId; schedule(); } },
        unmount() { cancelAnimationFrame(raf); raf = 0; images.clear(); canvas = null; context = null; skin = null; safeAssets = null; },
    };
})();
