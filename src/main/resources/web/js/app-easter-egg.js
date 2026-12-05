// GLaDOS Web Console - Easter Egg（Still Alive 彩蛋）
// 触发方式：2 秒内连点左上角版本号徽章 5 次 → 全屏 overlay。
// 音频在最后一次点击的同步调用栈内启动，以满足浏览器 autoplay 用户手势策略；
// 歌词与右侧 SVG 图案的时间轴由 audio.currentTime 驱动（或纯视觉模式的单调时钟），
// 绝不使用独立墙钟追赶音频，也绝不按歌曲总时长缩放事件时间。
(function () {
    'use strict';

    var CLICK_COUNT = 5;
    var CLICK_WINDOW_MS = 2000;
    var MAX_LINES = 6;          // 歌词视窗内保留的行数
    var ART_FADE_MS = 170;      // 切图透明度淡入时长（§6.4，仅一次，非无限循环）

    var clickTimestamps = [];
    var active = null;          // 当前 overlay 会话；同一时刻最多一份

    function init() {
        var badge = document.querySelector('.version-badge');
        if (!badge) { return; }
        badge.addEventListener('click', onBadgeClick);
    }

    function onBadgeClick() {
        var now = Date.now();
        clickTimestamps = clickTimestamps.filter(function (t) { return now - t <= CLICK_WINDOW_MS; });
        clickTimestamps.push(now);
        if (clickTimestamps.length >= CLICK_COUNT) {
            clickTimestamps = [];
            open();
        }
    }

    // =========================================================================
    // 打开与 DOM 结构
    // =========================================================================

    function open() {
        if (active) { return; }

        var s = {
            state: 'OPENING',
            closed: false,
            controller: new AbortController(),
            audio: null,
            overlay: null,
            view: null,
            data: null,
            timeline: [],
            cueIndex: 0,
            lines: [],                 // 已解析歌词行（每行含 segments）
            currentFrameIdx: -1,       // FRAME cue 的源帧索引（cue.text 整数）
            visualFrames: [],          // data.visualFrames（十幅 SVG 素材元数据）
            visualCues: [],            // data.visualCues（20 条 FRAME 语义映射）
            cueByKey: {},              // cueKey -> visualCue
            defaultArtBySource: {},    // sourceFrameIndex -> artId（服务端默认映射）
            artCache: {},              // artId -> { status, node }（受控解析后的 SVG 节点）
            currentArtId: '',          // 当前应显示的语义 ID
            currentSourceFrameIndex: -1,
            currentCueKey: '',
            lastRenderedArtId: '',
            lastLineSig: '',
            rafId: 0,
            fallbackMode: false,       // 纯视觉模式（无音频）
            fallbackBaseMs: 0,
            fallbackStart: 0,
            prevFocus: document.activeElement
        };
        active = s;

        // 必须在 badge click 的同步调用栈里创建并 play，不能等 fetch 完再启动。
        var audio = new Audio('/api/easter-egg/audio');
        audio.preload = 'auto';
        audio.volume = 0.9;
        s.audio = audio;

        s.view = createOverlay(s);
        lockScroll(true);
        s.overlay = s.view.overlay;
        s.overlay.focus();

        var playAttempt = audio.play();
        if (playAttempt && typeof playAttempt.catch === 'function') {
            playAttempt.catch(function (err) {
                if (s.closed) { return; }
                // autoplay 被拒（NotAllowedError）→ 等待用户按 Enter 播放；其余按无音频降级。
                if (err && err.name === 'NotAllowedError') {
                    enterWaiting(s);
                } else {
                    enterFallback(s);
                }
            });
        }

        wireAudio(s);
        wireKeyboard(s);
        wireResize(s);

        fetch('/api/easter-egg/data', {
            headers: { 'Accept': 'application/json' },
            signal: s.controller.signal
        })
            .then(function (response) {
                if (!response.ok) { throw new Error('HTTP ' + response.status); }
                return response.json();
            })
            .then(function (data) {
                if (s.closed || active !== s) { return; }
                startTimeline(s, data);
            })
            .catch(function (err) {
                if (err && err.name === 'AbortError') { return; }
                if (s.closed || active !== s) { return; }
                // 数据失败：仍可 Esc 退出；进入纯视觉错误态，不泄漏监听器。
                enterFallback(s);
            });
    }

    function createOverlay(s) {
        var overlay = document.createElement('div');
        overlay.className = 'easter-egg-overlay';
        overlay.setAttribute('role', 'dialog');
        overlay.setAttribute('aria-modal', 'true');
        overlay.setAttribute('aria-label', 'Still Alive 彩蛋');
        overlay.setAttribute('tabindex', '-1');

        var stage = document.createElement('div');
        stage.className = 'easter-egg-stage';

        var left = document.createElement('section');
        left.className = 'easter-egg-left';
        var portal = document.createElement('div');
        portal.className = 'easter-egg-portal';
        portal.setAttribute('aria-hidden', 'true');
        var lyrics = document.createElement('div');
        lyrics.className = 'easter-egg-lyrics';
        lyrics.setAttribute('aria-live', 'polite');
        var track = document.createElement('div');
        track.className = 'easter-egg-lyrics-track';
        lyrics.appendChild(track);
        left.appendChild(portal);
        left.appendChild(lyrics);

        var right = document.createElement('section');
        right.className = 'easter-egg-right';
        var frameLabel = document.createElement('div');
        frameLabel.className = 'easter-egg-frame-label';
        frameLabel.textContent = 'APERTURE SCIENCE  •  PERSONNEL FILE';
        var artStage = document.createElement('div');
        artStage.className = 'easter-egg-art-stage';
        artStage.setAttribute('aria-label', 'Still Alive 图案舞台');
        right.appendChild(frameLabel);
        right.appendChild(artStage);

        var hint = document.createElement('div');
        hint.className = 'easter-egg-hint';
        setHint(hint, '按 Esc 退出');

        stage.appendChild(left);
        stage.appendChild(right);
        overlay.appendChild(stage);
        overlay.appendChild(hint);
        document.body.appendChild(overlay);

        return {
            overlay: overlay,
            track: track,
            artStage: artStage,
            right: right,
            hint: hint
        };
    }

    function setHint(hint, text) {
        hint.textContent = text;
    }

    function lockScroll(locked) {
        document.body.classList.toggle('easter-egg-open', locked);
    }

    // =========================================================================
    // 键盘（仅 Esc 退出；Enter 播放/继续）
    // =========================================================================

    function wireKeyboard(s) {
        // capture 阶段消费，避免同时关闭底层抽屉或触发其他页面快捷键。
        function onKey(event) {
            if (s.closed || active !== s) { return; }
            if (event.key === 'Escape' || event.key === 'Esc') {
                event.preventDefault();
                event.stopPropagation();
                dispose(s);
                return;
            }
            if (event.key === 'Enter') {
                event.preventDefault();
                event.stopPropagation();
                resumeAudio(s);
                return;
            }
            if (event.key === 'Tab') {
                // 焦点陷阱：overlay 内无其他可聚焦元素，保持焦点在 overlay 上。
                event.preventDefault();
                s.overlay.focus();
            }
        }
        document.addEventListener('keydown', onKey, true);
        s.onKey = onKey;
    }

    function resumeAudio(s) {
        if (!s.audio || s.fallbackMode) { return; }
        var attempt = s.audio.play();
        if (attempt && typeof attempt.catch === 'function') {
            attempt.catch(function () {
                if (!s.closed) { enterFallback(s); }
            });
        }
    }

    function enterWaiting(s) {
        s.state = 'WAITING';
        setHint(s.view.hint, '按 Enter 播放 · 按 Esc 退出');
    }

    // =========================================================================
    // 音频事件与时钟
    // =========================================================================

    function wireAudio(s) {
        var audio = s.audio;

        function playHandler() {
            if (s.closed || active !== s) { return; }
            s.state = 'PLAYING';
            setHint(s.view.hint, '按 Esc 退出');
            if (!s.rafId) { s.rafId = requestAnimationFrame(function (t) { tick(s, t); }); }
        }
        function pauseHandler() {
            if (s.closed) { return; }
            s.state = 'PAUSED';
            s.rafId = 0; // 冻结画面，暂停时 currentTime 不动
        }
        function endedHandler() {
            if (s.closed || active !== s) { return; }
            s.state = 'ENDED';
            s.rafId = 0;
            // 音频结束：补齐尚未触发的末尾 cue，保留最终歌词与图案。
            renderAt(s, (audio.duration || 0) * 1000);
        }
        function errorHandler() {
            if (s.closed || active !== s) { return; }
            enterFallback(s);
        }
        function seekedHandler() {
            if (s.closed || active !== s) { return; }
            // seek：从时间零点重算歌词/图案，不重放历史逐字动画。
            restoreSnapshot(s, Math.max(0, (audio.currentTime || 0) * 1000));
        }
        function timeupdateHandler() {
            // 兜底：播放中若 RAF 未在跑，则重启（例如后台切回后）。
            if (!s.closed && !s.rafId && !audio.paused && !audio.ended && !s.fallbackMode) {
                s.rafId = requestAnimationFrame(function (t) { tick(s, t); });
            }
        }

        audio.addEventListener('play', playHandler);
        audio.addEventListener('pause', pauseHandler);
        audio.addEventListener('ended', endedHandler);
        audio.addEventListener('error', errorHandler);
        audio.addEventListener('seeked', seekedHandler);
        audio.addEventListener('timeupdate', timeupdateHandler);

        s.audioHandlers = {
            play: playHandler, pause: pauseHandler, ended: endedHandler,
            error: errorHandler, seeked: seekedHandler, timeupdate: timeupdateHandler
        };
    }

    function enterFallback(s) {
        if (s.fallbackMode) { return; } // 重复 error 不把单调时钟清零
        s.fallbackMode = true;
        s.state = 'VISUAL_ONLY';
        // 从当前已播放时间继续，不平滑到 0。
        s.fallbackBaseMs = Math.max(0, (s.audio.currentTime || 0) * 1000);
        s.fallbackStart = performance.now();
        setHint(s.view.hint, '按 Esc 退出');
        if (!s.rafId) { s.rafId = requestAnimationFrame(function (t) { tick(s, t); }); }
    }

    function elapsedMs(s, now) {
        if (s.fallbackMode) {
            return s.fallbackBaseMs + (now - s.fallbackStart);
        }
        return Math.max(0, (s.audio.currentTime || 0) * 1000);
    }

    function tick(s, now) {
        if (s.closed || active !== s) { return; }
        s.rafId = 0;
        var t = elapsedMs(s, now);
        renderAt(s, t);
        if (s.closed || active !== s) { return; }
        if (s.fallbackMode || (!s.audio.paused && !s.audio.ended)) {
            s.rafId = requestAnimationFrame(function (n) { tick(s, n); });
        }
    }

    function startTimeline(s, data) {
        s.data = data;
        s.timeline = data.timeline || [];
        s.visualFrames = data.visualFrames || [];
        s.visualCues = data.visualCues || [];
        buildVisualIndex(s);
        s.state = s.fallbackMode ? 'VISUAL_ONLY' : 'PLAYING';
        if (!s.visualFrames.length || !s.visualCues.length) {
            // 服务端缺视觉目录：失败关闭，提示版本不匹配，绝不自行拼 20 时点常量。
            showArtMissing(s, '图案数据版本不匹配');
        } else {
            loadVisualCatalog(s);
        }
        if (!s.timeline.length) { return; }
        // 数据到达后按当前音频时间重建画面（不追赶历史动画）。
        restoreSnapshot(s, elapsedMs(s, performance.now()));
        if (!s.rafId && (s.fallbackMode || (!s.audio.paused && !s.audio.ended))) {
            s.rafId = requestAnimationFrame(function (t) { tick(s, t); });
        }
    }

    /** 以服务端下发的 visualCues/visualFrames 建立 cueKey 与默认源索引映射。 */
    function buildVisualIndex(s) {
        s.cueByKey = {};
        s.defaultArtBySource = {};
        for (var i = 0; i < s.visualCues.length; i++) {
            s.cueByKey[s.visualCues[i].cueKey] = s.visualCues[i];
        }
        for (var j = 0; j < s.visualFrames.length; j++) {
            var vf = s.visualFrames[j];
            s.defaultArtBySource[String(vf.defaultSourceFrameIndex)] = vf.artId;
        }
    }

    // =========================================================================
    // 渲染
    // =========================================================================

    function restoreSnapshot(s, t) {
        s.cueIndex = 0;
        s.lines = [];
        s.currentFrameIdx = -1;
        s.currentArtId = '';
        s.currentSourceFrameIndex = -1;
        s.currentCueKey = '';
        s.lastLineSig = '';
        s.lastRenderedArtId = '';
        renderAt(s, t);
    }

    function renderAt(s, t) {
        var timeline = s.timeline;
        while (s.cueIndex < timeline.length && timeline[s.cueIndex].timeMs <= t) {
            applyCue(s, timeline[s.cueIndex]);
            s.cueIndex++;
        }
        renderVisualFrame(s);
        renderLyrics(s, t);
    }

    function applyCue(s, cue) {
        switch (cue.type) {
            case 'LYRIC_LINE':
                s.lines.push({ segments: [{ text: cue.text, startMs: cue.timeMs, interval: cue.interval }] });
                break;
            case 'LYRIC_CONTINUE': {
                var last = s.lines[s.lines.length - 1];
                if (last) {
                    last.segments.push({ text: cue.text, startMs: cue.timeMs, interval: cue.interval });
                } else {
                    s.lines.push({ segments: [{ text: cue.text, startMs: cue.timeMs, interval: cue.interval }] });
                }
                break;
            }
            case 'FRAME': {
                var idx = parseInt(cue.text, 10);
                if (!isNaN(idx)) {
                    s.currentFrameIdx = idx;
                    s.currentSourceFrameIndex = idx;
                    resolveVisualCue(s, cue.timeMs, idx);
                }
                break;
            }
            case 'CLEAR_LYRICS':
                s.lines = [];
                s.lastLineSig = '';
                break;
            case 'CREDITS':
            case 'END':
            default:
                break;
        }
    }

    function visibleText(line, t) {
        var out = '';
        for (var i = 0; i < line.segments.length; i++) {
            var seg = line.segments[i];
            if (t < seg.startMs) { break; }
            var len = seg.text.length;
            if (len === 0) { continue; }
            if (seg.interval > 0) {
                // interval 为整行打字总时长（秒），每字均匀分摊（沿用参考实现语义）。
                var charMs = seg.interval * 1000 / len;
                var n = Math.floor((t - seg.startMs) / charMs);
                if (n <= 0) { out += ''; } else {
                    out += seg.text.substring(0, Math.min(len, n));
                }
            } else {
                out += seg.text;
            }
        }
        return out;
    }

    /** 按 cueKey（timeMs+源索引）解析语义 ID；服务端映射缺失时退回默认源索引映射。 */
    function resolveVisualCue(s, timeMs, sourceIdx) {
        var key = 'frame:' + timeMs + ':' + sourceIdx;
        var vc = s.cueByKey[key];
        if (vc) {
            s.currentArtId = vc.artId;
            s.currentCueKey = vc.cueKey;
        } else {
            s.currentArtId = s.defaultArtBySource[String(sourceIdx)] || '';
            s.currentCueKey = key;
        }
    }

    function renderVisualFrame(s) {
        var artId = s.currentArtId;
        if (!artId) {
            if (s.lastRenderedArtId !== '') {
                s.lastRenderedArtId = '';
                clearArt(s);
            }
            return;
        }
        // 同一语义 ID 不重建节点、不重放淡入（SVG-16：atom→atom 不闪烁）。
        if (artId !== s.lastRenderedArtId) {
            s.lastRenderedArtId = artId;
            showArt(s, artId);
        }
        updateArtMeta(s);
    }

    function clearArt(s) {
        var stage = s.view.artStage;
        if (stage) { stage.replaceChildren(); }
    }

    function showArt(s, artId) {
        var stage = s.view.artStage;
        if (!stage) { return; }
        var entry = s.artCache[artId];
        if (!entry || entry.status === 'error') {
            showArtUnavailable(s);
            return;
        }
        if (entry.status === 'ready') {
            mountArt(s, artId, entry.node);
        }
        // status === 'loading'：loadArt 的 promise 回调在就绪后补挂。
    }

    function mountArt(s, artId, node) {
        var stage = s.view.artStage;
        if (!stage || s.closed || active !== s) { return; }
        if (s.currentArtId !== artId) { return; } // 已切到别的图，丢弃旧挂载
        var svg = node.cloneNode(true);
        svg.classList.add('easter-egg-art');
        svg.setAttribute('aria-hidden', 'false');
        stage.replaceChildren(svg);
        updateArtMeta(s);
        fitVisualStage(s);
        if (!reducedMotion()) {
            svg.style.opacity = '0';
            svg.style.transition = 'opacity ' + ART_FADE_MS + 'ms ease-out';
            requestAnimationFrame(function () {
                if (svg.isConnected) { svg.style.opacity = '1'; }
            });
        }
    }

    function showArtUnavailable(s) {
        showArtMissing(s, '图案暂不可用');
    }

    function showArtMissing(s, text) {
        var stage = s.view.artStage;
        if (!stage) { return; }
        stage.replaceChildren();
        var msg = document.createElement('div');
        msg.className = 'easter-egg-art-missing';
        msg.textContent = text;
        stage.appendChild(msg);
    }

    function updateArtMeta(s) {
        var stage = s.view.artStage;
        if (!stage) { return; }
        var svg = stage.querySelector('.easter-egg-art');
        if (!svg) { return; }
        svg.dataset.artId = s.currentArtId || '';
        svg.dataset.sourceFrameIndex = String(s.currentSourceFrameIndex);
        svg.dataset.cueKey = s.currentCueKey || '';
    }

    function reducedMotion() {
        return !!(window.matchMedia &&
            window.matchMedia('(prefers-reduced-motion: reduce)').matches);
    }

    function renderLyrics(s, t) {
        var track = s.view.track;
        var visible = s.lines.slice(-MAX_LINES);
        var sig = s.lines.length + '|' + visible.map(function (l) { return l.segments[0].startMs; }).join(',');

        if (sig !== s.lastLineSig) {
            // 结构变化：重建歌词行（新行加入 / 清歌词 / 旧行移除）。
            track.replaceChildren();
            for (var i = 0; i < visible.length; i++) {
                var lineEl = document.createElement('div');
                lineEl.className = 'egg-line';
                if (i === visible.length - 1) { lineEl.classList.add('egg-line-current'); }
                track.appendChild(lineEl);
            }
            s.lastLineSig = sig;
        }

        // 逐帧更新每行可见文本（当前行打字机效果）。
        var children = track.children;
        for (var j = 0; j < visible.length && j < children.length; j++) {
            var text = visibleText(visible[j], t);
            if (children[j].textContent !== text) {
                children[j].textContent = text;
            }
            children[j].classList.toggle('egg-line-current', j === visible.length - 1);
        }
    }

    // =========================================================================
    // SVG 素材加载与受控解析（DOMParser + 白名单扫描，绝不 innerHTML 注入）
    // =========================================================================

    function loadVisualCatalog(s) {
        for (var i = 0; i < s.visualFrames.length; i++) {
            var vf = s.visualFrames[i];
            loadArt(s, vf.artId, vf.svgPath);
        }
    }

    function loadArt(s, artId, svgPath) {
        if (s.artCache[artId]) { return; }
        var entry = { status: 'loading', node: null };
        s.artCache[artId] = entry;

        if (!isSafeSvgPath(svgPath)) {
            entry.status = 'error';
            if (s.currentArtId === artId) { showArtUnavailable(s); }
            return;
        }

        var vf = findVisualFrame(s, artId);
        var url = svgPath + (vf && vf.assetVersion ? '?v=' + vf.assetVersion : '');
        fetch(url, {
            headers: { 'Accept': 'image/svg+xml' },
            signal: s.controller.signal
        })
            .then(function (response) {
                if (!response.ok) { throw new Error('HTTP ' + response.status); }
                return response.text();
            })
            .then(function (text) {
                if (s.closed || active !== s) { return; }
                var node = prepareSvg(text);
                entry.status = node ? 'ready' : 'error';
                entry.node = node;
                if (entry.status === 'ready' && s.currentArtId === artId) {
                    mountArt(s, artId, node);
                } else if (entry.status === 'error' && s.currentArtId === artId) {
                    showArtUnavailable(s);
                }
            })
            .catch(function (err) {
                if (err && err.name === 'AbortError') { return; }
                entry.status = 'error';
                if (s.currentArtId === artId && !s.closed) { showArtUnavailable(s); }
            });
    }

    /** 只允许指向 /assets/easter-egg/ 的相对路径；拒绝绝对 URL / data: / 越界。 */
    function isSafeSvgPath(svgPath) {
        if (typeof svgPath !== 'string' || !svgPath) { return false; }
        return svgPath.indexOf('/assets/easter-egg/') === 0 &&
            svgPath.indexOf('//') < 0 &&
            svgPath.indexOf('data:') < 0 &&
            svgPath.indexOf('../') < 0;
    }

    function findVisualFrame(s, artId) {
        for (var i = 0; i < s.visualFrames.length; i++) {
            if (s.visualFrames[i].artId === artId) { return s.visualFrames[i]; }
        }
        return null;
    }

    /**
     * 用 DOMParser 解析并扫描白名单：拒绝 script/foreignObject/iframe/image/style/
     * link/use/a/object/embed、on* 事件属性，以及任何非局部（非 url(#id)）的外部引用。
     * 通过后返回根 <svg> 节点，供 mountArt 克隆挂载（其内容从未经 innerHTML 写入）。
     */
    function prepareSvg(text) {
        var doc;
        try {
            doc = new DOMParser().parseFromString(text, 'image/svg+xml');
        } catch (e) {
            return null;
        }
        if (!doc || doc.getElementsByTagName('parsererror').length) { return null; }
        var root = doc.documentElement;
        if (!root || root.tagName.toLowerCase() !== 'svg') { return null; }

        var FORBIDDEN = ['script', 'foreignobject', 'iframe', 'image', 'style',
            'link', 'use', 'a', 'object', 'embed'];
        var all = doc.getElementsByTagName('*');
        for (var i = 0; i < all.length; i++) {
            var el = all[i];
            if (FORBIDDEN.indexOf(el.tagName.toLowerCase()) >= 0) { return null; }
            var attrs = el.attributes;
            for (var j = 0; j < attrs.length; j++) {
                var name = attrs[j].name.toLowerCase();
                var value = attrs[j].value;
                if (name.indexOf('on') === 0) { return null; } // on* 事件
                if (name === 'href' || name === 'xlink:href' || name === 'src') {
                    if (value && value.charAt(0) !== '#') { return null; } // 外部引用
                }
                if (/url\(/.test(value)) {
                    if (!/url\(\s*#/.test(value)) { return null; } // 非局部 url()
                }
            }
        }
        return root;
    }

    // =========================================================================
    // SVG 舞台等比缩放（正方形 min(w,h)，禁止 scaleX != scaleY / object-fit:fill）
    // =========================================================================

    function fitVisualStage(s) {
        var stage = s.view.artStage;
        if (!stage) { return; }
        var availW = stage.clientWidth;
        var availH = stage.clientHeight;
        if (availW <= 0 || availH <= 0) { return; }
        var side = Math.min(availW, availH);
        var svg = stage.querySelector('.easter-egg-art');
        if (svg) {
            svg.style.width = side + 'px';
            svg.style.height = side + 'px';
        }
    }

    function wireResize(s) {
        function onResize() {
            if (s.closed || active !== s) { return; }
            fitVisualStage(s);
        }
        window.addEventListener('resize', onResize);
        s.onResize = onResize;
    }

    // =========================================================================
    // 清理（幂等）
    // =========================================================================

    function dispose(s) {
        if (!s || s.closed) { return; }
        s.closed = true;
        s.state = 'CLOSING';

        // 1. 取消挂起的 RAF。
        if (s.rafId) { cancelAnimationFrame(s.rafId); s.rafId = 0; }

        // 2. 中止数据与 SVG 素材请求；旧 Promise 返回时经 s.closed 校验，不会复活 overlay。
        if (s.controller) { s.controller.abort(); }

        // 3. 清理音频：暂停、撤销 source、移除监听器。
        var audio = s.audio;
        if (audio) {
            try { audio.pause(); } catch (e) { /* ignore */ }
            if (s.audioHandlers) {
                audio.removeEventListener('play', s.audioHandlers.play);
                audio.removeEventListener('pause', s.audioHandlers.pause);
                audio.removeEventListener('ended', s.audioHandlers.ended);
                audio.removeEventListener('error', s.audioHandlers.error);
                audio.removeEventListener('seeked', s.audioHandlers.seeked);
                audio.removeEventListener('timeupdate', s.audioHandlers.timeupdate);
            }
            audio.removeAttribute('src');
            try { audio.load(); } catch (e) { /* ignore */ }
        }

        // 4. 移除键盘、尺寸、焦点陷阱与 body 滚动锁。
        if (s.onKey) { document.removeEventListener('keydown', s.onKey, true); }
        if (s.onResize) { window.removeEventListener('resize', s.onResize); }
        lockScroll(false);

        // 5. 移除 overlay DOM，恢复焦点。
        if (s.view && s.view.overlay && s.view.overlay.parentNode) {
            s.view.overlay.parentNode.removeChild(s.view.overlay);
        }
        var restore = s.prevFocus;
        if (restore && typeof restore.focus === 'function' && restore.isConnected) {
            try { restore.focus(); } catch (e) { /* ignore */ }
        }

        // 6. 清空当前实例与触发状态。
        if (active === s) { active = null; }
        s.state = 'CLOSED';
    }

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', init, { once: true });
    } else {
        init();
    }
})();
