// 共用启动标记：后台启动时顺时针旋转；就绪后扩张、回缩、渐显主体并睁眼；异常状态展示蛛网锁停或碎片下落。
(function () {
    const Desk = window.Desk || (window.Desk = {});
    const SPEED = 450; // 每 0.8 秒一圈。
    const PULSE_MS = 1200;
    const PEAK_MS = 340;
    const EYE_PAUSE_MS = 100;
    const EYE_OPEN_MS = 320;
    const SUCCESS_MS = PULSE_MS + EYE_PAUSE_MS + EYE_OPEN_MS;
    const READY_HOLD_MS = 350;
    const TIMEOUT_MS = 2400;
    const FAILURE_MS = 1800;
    const FAILURE_DRIFT = [[-5, 118, -12], [4, 132, 16], [-4, 126, -10], [5, 146, 18],
        [-4, 160, -15], [3, 184, 13], [5, 154, 18], [-4, 138, -12],
        [3, 172, 14], [-5, 194, -18], [4, 146, 16], [-3, 160, -10],
        [5, 180, 18], [-4, 204, -14], [4, 168, 12], [-3, 188, -16]];
    const clamp = (n) => Math.max(0, Math.min(1, n));
    const smooth = (n) => { const p = clamp(n); return p * p * (3 - 2 * p); };
    const smoothStepIntegral = (n) => {
        const p = clamp(n);
        return p * p * p - .5 * p * p * p * p;
    };
    const timeoutSpinProgress = (value) => {
        const p = clamp(value);
        if (p < .38) return p;
        if (p < .62) {
            const q = (p - .38) / .24;
            return .38 + .24 * (q - .56 * smoothStepIntegral(q));
        }
        if (p < .84) {
            const q = (p - .62) / .22;
            const first = .24 * (1 - .56 * .5);
            return .38 + first + .22 * (.44 * q - .30 * smoothStepIntegral(q));
        }
        const q = (p - .84) / .16;
        const first = .24 * (1 - .56 * .5);
        const second = .22 * (.44 - .30 * .5);
        return .38 + first + second + .16 * (.14 * q - .14 * smoothStepIntegral(q));
    };
    const WEB_MARKUP = `<svg class="startup-web" viewBox="0 0 336 336" aria-hidden="true" focusable="false"><path class="startup-web-spoke" pathLength="1" d="M151.67 37.20 L165 164 M151.67 37.20 L148.15 3.72" />
                    <path class="startup-web-spoke" pathLength="1" d="M216.24 54.11 L165 164 M216.24 54.11 L231.00 22.46" />
                    <path class="startup-web-spoke" pathLength="1" d="M274.85 89.91 L165 164 M274.85 89.91 L309.12 66.79" />
                    <path class="startup-web-spoke" pathLength="1" d="M288.45 155.37 L165 164 M288.45 155.37 L321.04 153.09" />
                    <path class="startup-web-spoke" pathLength="1" d="M280.83 223.02 L165 164 M280.83 223.02 L314.19 240.02" />
                    <path class="startup-web-spoke" pathLength="1" d="M226.16 265.79 L165 164 M226.16 265.79 L245.24 297.55" />
                    <path class="startup-web-spoke" pathLength="1" d="M160.59 290.17 L165 164 M160.59 290.17 L159.43 323.48" />
                    <path class="startup-web-spoke" pathLength="1" d="M88.28 273.56 L165 164 M88.28 273.56 L66.19 305.12" />
                    <path class="startup-web-spoke" pathLength="1" d="M54.54 210.89 L165 164 M54.54 210.89 L20.08 225.52" />
                    <path class="startup-web-spoke" pathLength="1" d="M38.62 139.43 L165 164 M38.62 139.43 L5.25 132.95" />
                    <path class="startup-web-spoke" pathLength="1" d="M73.96 82.03 L165 164 M73.96 82.03 L47.75 58.42" />
                    <path class="startup-web-spoke" pathLength="1" d="M126.63 38.49 L165 164 M126.63 38.49 L114.65 -0.68" />
                    <path class="startup-web-arc" pathLength="1" d="M162.01 135.60 Q168.69 140.94 176.48 139.38 Q180.25 146.59 189.61 147.40 Q186.43 156.40 192.65 162.07 Q188.32 168.91 190.95 177.22 Q181.75 179.22 178.70 186.80 Q170.21 184.94 164.01 192.26 Q157.10 186.97 147.82 188.54 Q147.29 178.81 140.26 174.50 Q143.25 166.05 136.69 158.50 Q143.81 153.62 144.61 145.64 Q152.75 144.36 156.40 135.88 Q160.25 140.83 162.01 135.60 Z" />
                    <path class="startup-web-arc" pathLength="1" d="M159.56 112.26 Q171.54 123.20 185.91 119.16 Q191.95 133.22 209.82 133.77 Q206.41 149.32 215.37 160.48 Q206.25 172.69 212.26 188.08 Q194.61 190.90 189.95 205.53 Q175.07 204.46 163.20 215.48 Q151.02 204.64 133.70 208.70 Q133.69 190.17 119.93 183.13 Q122.96 167.96 113.44 153.98 Q127.52 145.64 127.86 130.56 Q143.35 129.29 149.34 112.79 Q155.82 119.22 159.56 112.26 Z" />
                    <path class="startup-web-arc" pathLength="1" d="M156.79 85.89 Q174.58 104.22 196.57 96.31 Q208.17 114.70 232.67 118.36 Q225.72 142.47 241.04 158.68 Q225.43 176.73 236.35 200.36 Q212.43 207.09 202.68 226.70 Q179.77 223.33 162.29 241.72 Q144.51 223.54 117.74 231.49 Q114.84 205.92 96.96 192.88 Q103.36 169.81 87.15 148.87 Q110.09 137.09 108.92 113.51 Q130.32 108.40 141.36 86.68 Q151.54 98.33 156.79 85.89 Z" />
                    <path class="startup-web-arc" pathLength="1" d="M153.81 57.49 Q178.85 77.51 208.04 71.69 Q222.17 98.70 257.27 101.76 Q245.35 135.51 268.70 156.75 Q252.43 182.41 262.30 213.58 Q227.81 221.07 216.38 249.50 Q184.55 242.51 161.30 269.99 Q135.36 250.14 100.56 256.03 Q98.57 219.52 72.21 203.39 Q83.43 171.69 58.84 143.36 Q85.55 125.07 88.53 95.15 Q119.07 90.36 132.77 58.57 Q147.19 77.10 153.81 57.49 Z" />
                    <path class="startup-web-arc" pathLength="1" d="M150.18 23.00 Q182.81 52.80 221.98 41.80 Q238.44 80.12 287.15 81.61 Q277.85 123.98 302.27 154.40 Q277.42 187.67 293.80 229.63 Q245.69 237.32 233.01 277.19 Q192.45 274.27 160.10 304.30 Q126.89 274.75 79.69 285.83 Q79.66 235.33 42.17 216.14 Q50.43 174.80 24.46 136.68 Q62.85 113.95 63.77 72.85 Q106.00 69.40 122.33 24.43 Q139.99 41.95 150.18 23.00 Z" />
                    <circle class="startup-web-knot" cx="165" cy="164" r="1.8" /></svg>`;

    Desk.createStartupMark = function (host) {
        const el = host || document.createElement('div');
        el.classList.add('startup-mark');
        el.setAttribute('aria-hidden', 'true');
        el.innerHTML = '<div class="startup-ring-scale"><img class="startup-ring" src="assets/glados-startup-ring.svg" alt="" draggable="false"></div>'
            + '<img class="startup-core startup-core-dark" src="assets/glados-startup-core.svg" alt="" draggable="false">'
            + '<img class="startup-core startup-core-light" src="assets/glados-startup-core-light.svg" alt="" draggable="false">'
            + '<img class="startup-eye" src="assets/glados-startup-eye.svg" alt="" draggable="false">'
            + WEB_MARKUP
            + '<div class="startup-failure-fragments"><img class="startup-failure-fragment" src="assets/glados-startup-shard-01.svg" alt="" draggable="false"><img class="startup-failure-fragment" src="assets/glados-startup-shard-02.svg" alt="" draggable="false"><img class="startup-failure-fragment" src="assets/glados-startup-shard-03.svg" alt="" draggable="false"><img class="startup-failure-fragment" src="assets/glados-startup-shard-04.svg" alt="" draggable="false"><img class="startup-failure-fragment" src="assets/glados-startup-shard-05.svg" alt="" draggable="false"><img class="startup-failure-fragment" src="assets/glados-startup-shard-06.svg" alt="" draggable="false"><img class="startup-failure-fragment" src="assets/glados-startup-shard-07.svg" alt="" draggable="false"><img class="startup-failure-fragment" src="assets/glados-startup-shard-08.svg" alt="" draggable="false"><img class="startup-failure-fragment" src="assets/glados-startup-shard-09.svg" alt="" draggable="false"><img class="startup-failure-fragment" src="assets/glados-startup-shard-10.svg" alt="" draggable="false"><img class="startup-failure-fragment" src="assets/glados-startup-shard-11.svg" alt="" draggable="false"><img class="startup-failure-fragment" src="assets/glados-startup-shard-12.svg" alt="" draggable="false"><img class="startup-failure-fragment" src="assets/glados-startup-shard-13.svg" alt="" draggable="false"><img class="startup-failure-fragment" src="assets/glados-startup-shard-14.svg" alt="" draggable="false"><img class="startup-failure-fragment" src="assets/glados-startup-shard-15.svg" alt="" draggable="false"><img class="startup-failure-fragment" src="assets/glados-startup-shard-16.svg" alt="" draggable="false"></div>'
            + '<span class="startup-failure-badge"><svg viewBox="0 0 48 48" fill="none" stroke="currentColor" stroke-width="2.5" stroke-linecap="round"><circle cx="24" cy="24" r="18"/><path d="M24 13v13m0 8h.01"/></svg></span>';
        const ring = el.querySelector('.startup-ring');
        const scaleLayer = el.querySelector('.startup-ring-scale');
        const cores = el.querySelectorAll('.startup-core');
        const eye = el.querySelector('.startup-eye');
        const web = el.querySelector('.startup-web');
        const webSpokes = [...el.querySelectorAll('.startup-web-spoke')];
        const webArcs = [...el.querySelectorAll('.startup-web-arc')];
        const webKnots = [...el.querySelectorAll('.startup-web-knot')];
        const fragments = [...el.querySelectorAll('.startup-failure-fragment')];
        const fragmentLayer = el.querySelector('.startup-failure-fragments');
        const failureBadge = el.querySelector('.startup-failure-badge');
        const reduced = matchMedia('(prefers-reduced-motion: reduce)');
        let state = 'idle';
        let frame = 0, holdTimer = 0, angle = 0, previousTime = null;
        let completion = null, resolveCompletion = null, disposed = false;
        let activeFaultFrame = null;

        function setState(next) { state = next; el.dataset.state = next; }
        function paint(rotation, scale, opacity, eyeOpening = opacity) {
            angle = rotation;
            ring.style.transform = `rotate(${rotation}deg)`;
            scaleLayer.style.transform = `scale(${scale})`;
            cores.forEach((core) => { core.style.opacity = String(opacity); });
            eye.style.opacity = String(Math.min(1, eyeOpening * 4));
            eye.style.transform = `scaleY(${eyeOpening})`;
        }
        function resetFaultVisuals() {
            ring.style.opacity = '1';
            scaleLayer.style.opacity = '1';
            web.style.opacity = '0';
            web.style.transform = 'scale(.96)';
            webSpokes.forEach((line) => { line.style.strokeDashoffset = '1'; });
            webArcs.forEach((line) => { line.style.strokeDashoffset = '1'; });
            webKnots.forEach((knot) => { knot.style.opacity = '0'; });
            fragmentLayer.style.opacity = '0';
            fragments.forEach((fragment) => { fragment.style.opacity = '0'; fragment.style.transform = ''; });
            failureBadge.style.opacity = '0';
            failureBadge.style.visibility = 'hidden';
            el.style.transform = '';
        }
        function cancel() {
            cancelAnimationFrame(frame);
            clearTimeout(holdTimer);
            frame = holdTimer = 0;
            activeFaultFrame = null;
            if (resolveCompletion) resolveCompletion(false);
            resolveCompletion = completion = null;
        }
        function spin(now) {
            if (disposed || state !== 'loading' || reduced.matches) return;
            if (previousTime !== null) angle += (now - previousTime) * SPEED / 1000;
            previousTime = now;
            paint(angle, 1, 0);
            frame = requestAnimationFrame(spin);
        }
        function resetAppearance() {
            el.style.transform = '';
            resetFaultVisuals();
        }
        function start() {
            if (disposed || state === 'loading') return;
            cancel();
            resetAppearance();
            angle = 0;
            previousTime = performance.now();
            setState('loading');
            paint(0, 1, 0);
            if (!reduced.matches) frame = requestAnimationFrame(spin);
        }
        function settled(finalAngle) {
            if (disposed || state !== 'success') return;
            paint(finalAngle, 1, 1);
            setState('ready');
            el.dispatchEvent(new Event('startup-ready'));
            holdTimer = setTimeout(() => {
                holdTimer = 0;
                if (resolveCompletion) resolveCompletion(true);
                resolveCompletion = null;
            }, READY_HOLD_MS);
        }
        function complete() {
            if (disposed) return Promise.resolve(false);
            if (completion) return completion;
            cancelAnimationFrame(frame);
            frame = 0;
            if (state === 'loading' && previousTime !== null && !reduced.matches) {
                angle += (performance.now() - previousTime) * SPEED / 1000;
            }
            resetAppearance();
            const from = angle;
            const target = Math.ceil((from + SPEED * PULSE_MS / 2000) / 360) * 360;
            const distance = target - from;
            const velocity = SPEED * PULSE_MS / 1000;
            const began = performance.now();
            completion = new Promise((resolve) => { resolveCompletion = resolve; });
            setState('success');
            paint(from, 1, 0);
            function finishFrame(now) {
                if (disposed || state !== 'success') return;
                const elapsed = now - began;
                const p = clamp(elapsed / PULSE_MS);
                const rotation = from + velocity * (p * p * p - 2 * p * p + p)
                    + distance * (-2 * p * p * p + 3 * p * p);
                const scale = elapsed < PEAK_MS ? 1 + .13 * smooth(elapsed / PEAK_MS)
                    : 1 + .13 * (1 - smooth((elapsed - PEAK_MS) / (PULSE_MS - PEAK_MS)));
                paint(rotation, scale, smooth((elapsed - PEAK_MS) / (PULSE_MS - PEAK_MS)),
                    smooth((elapsed - PULSE_MS - EYE_PAUSE_MS) / EYE_OPEN_MS));
                if (elapsed >= SUCCESS_MS) settled(target);
                else frame = requestAnimationFrame(finishFrame);
            }
            if (reduced.matches) settled(0);
            else frame = requestAnimationFrame(finishFrame);
            return completion;
        }
        function renderWeb(progress) {
            const p = clamp(progress);
            web.style.opacity = String(smooth(p / .16));
            web.style.transform = `scale(${.96 + .04 * p})`;
            webSpokes.forEach((line, index) => {
                const lineProgress = smooth(clamp((p - index * .012) / .30));
                line.style.strokeDashoffset = String(1 - lineProgress);
            });
            webArcs.forEach((line, index) => {
                const lineProgress = smooth(clamp((p - [.16, .29, .42, .55, .68][index]) / .30));
                line.style.strokeDashoffset = String(1 - lineProgress);
            });
            webKnots.forEach((knot) => { knot.style.opacity = String(smooth((p - .25) / .12) * .9); });
        }
        function renderFailure(progress) {
            const p = clamp(progress);
            const breakProgress = smooth((p - .29) / .71);
            const shardRise = smooth((breakProgress - .02) / .18);
            const shardFade = smooth((breakProgress - .78) / .22);
            fragmentLayer.style.opacity = '1';
            ring.style.opacity = String(1 - shardRise);
            const shake = !reduced.matches && p < .31 ? Math.sin(p * Math.PI * 14) * 6 * (1 - p / .31) : 0;
            el.style.transform = `translateX(${shake}px)`;
            fragments.forEach((fragment, index) => {
                const [x, y, rotation] = FAILURE_DRIFT[index];
                const fall = smooth(clamp((breakProgress - index * .018) / .982));
                const visible = smooth((fall - .03) / .18) * (1 - shardFade);
                fragment.style.opacity = String(visible);
                fragment.style.transform = `translate(${x * fall}px, ${y * fall * fall}px) scale(${1 - .12 * fall}) rotate(${rotation * fall}deg)`;
            });
            if (p >= 1) {
                el.style.transform = '';
                fragments.forEach((fragment) => { fragment.style.opacity = '0'; });
                failureBadge.style.opacity = '1';
                failureBadge.style.visibility = 'visible';
            } else {
                failureBadge.style.opacity = '0';
                failureBadge.style.visibility = 'hidden';
            }
        }
        function fail(reason) {
            if (disposed) return;
            const kind = reason === 'timeout' ? 'timeout' : 'failed';
            if (state === kind && activeFaultFrame) return;
            cancel();
            resetAppearance();
            const from = angle;
            const duration = kind === 'timeout' ? TIMEOUT_MS : FAILURE_MS;
            const began = performance.now();
            setState(kind);
            activeFaultFrame = (now) => {
                if (disposed || state !== kind) return;
                const p = reduced.matches ? 1 : clamp((now - began) / duration);
                if (kind === 'timeout') {
                    const lock = smooth(clamp((p - .62) / .38));
                    const jitter = lock * (1 - p) * Math.sin((p - .62) * Math.PI * 11) * 2.2;
                    paint(from + SPEED * TIMEOUT_MS / 1000 * timeoutSpinProgress(p) + jitter, 1, 0);
                    renderWeb(p);
                    fragmentLayer.style.opacity = '0';
                    failureBadge.style.opacity = '0';
                    failureBadge.style.visibility = 'hidden';
                } else {
                    paint(from + SPEED * FAILURE_MS / 2000 * .52 * p, 1, 0);
                    renderFailure(p);
                    web.style.opacity = '0';
                }
                if (p < 1) frame = requestAnimationFrame(activeFaultFrame);
                else { activeFaultFrame = null; frame = 0; }
            };
            if (reduced.matches) activeFaultFrame(performance.now());
            else frame = requestAnimationFrame(activeFaultFrame);
        }
        function stop() {
            cancel();
            resetAppearance();
            angle = 0; previousTime = null;
            setState('idle');
            paint(0, 1, 1);
        }
        function onMotionChange() {
            cancelAnimationFrame(frame);
            frame = 0;
            if (state === 'loading') {
                previousTime = performance.now();
                paint(reduced.matches ? 0 : angle, 1, 0);
                if (!reduced.matches) frame = requestAnimationFrame(spin);
            } else if (state === 'success' && reduced.matches) settled(0);
            else if ((state === 'timeout' || state === 'failed') && activeFaultFrame) frame = requestAnimationFrame(activeFaultFrame);
        }
        reduced.addEventListener('change', onMotionChange);
        stop();
        return {
            el, start, complete, stop, fail,
            get state() { return state; },
            destroy() { disposed = true; cancel(); reduced.removeEventListener('change', onMotionChange); },
        };
    };
})();
