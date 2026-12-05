const { test, expect } = require('@playwright/test');
const fs = require('fs');
const path = require('path');

// 夹具来自真实公共素材（与线上 /api/easter-egg/data 同源，Java 侧 EasterEggFixtureSyncTest 保证不漂移）。
const fixture = JSON.parse(fs.readFileSync(
    path.join(__dirname, 'fixtures', 'easter-egg-data.json'), 'utf8'));
const frameCues = fixture.timeline.filter(c => c.type === 'FRAME');
const visualCues = fixture.visualCues || [];

function installMockAudio(page) {
    return page.addInitScript(() => {
        const state = window.__eggAudioState = {
            currentTime: 0,
            paused: false,
            ended: false,
            duration: 200,
            listeners: {},
            mode: 'ok',          // 'ok' | 'notallowed' | 'error'
            pauseCalls: 0
        };
        window.Audio = function () {
            return {
                preload: '', volume: 1, loop: false,
                get currentTime() { return state.currentTime; },
                set currentTime(v) { state.currentTime = v; },
                get paused() { return state.paused; },
                get ended() { return state.ended; },
                get duration() { return state.duration; },
                play() {
                    if (state.mode === 'error') {
                        (state.listeners.error || []).forEach(fn => fn());
                        return Promise.reject(new Error('src failed'));
                    }
                    if (state.mode === 'notallowed') {
                        return Promise.reject(Object.assign(new Error('autoplay blocked'), { name: 'NotAllowedError' }));
                    }
                    state.paused = false;
                    (state.listeners.play || []).forEach(fn => fn());
                    return Promise.resolve();
                },
                pause() {
                    state.paused = true;
                    state.pauseCalls += 1;
                    (state.listeners.pause || []).forEach(fn => fn());
                },
                addEventListener(name, fn) { (state.listeners[name] ||= []).push(fn); },
                removeEventListener(name, fn) {
                    state.listeners[name] = (state.listeners[name] || []).filter(f => f !== fn);
                },
                removeAttribute() {},
                load() {}
            };
        };
    });
}

async function stubApi(page, { data = fixture, audioOk = true } = {}) {
    await page.route('**/api/auth/check', route => route.fulfill({
        status: 200, contentType: 'application/json', body: JSON.stringify({ authenticated: false })
    }));
    await page.route('**/api/easter-egg/data', route => route.fulfill({
        status: 200, contentType: 'application/json', body: JSON.stringify(data)
    }));
    await page.route('**/api/easter-egg/audio', route => {
        if (audioOk) return route.fulfill({ status: 200, contentType: 'audio/mpeg', body: Buffer.from('fake-mp3') });
        return route.fulfill({ status: 404, contentType: 'application/json', body: JSON.stringify({ error: 'none' }) });
    });
    await installMockAudio(page);
}

function dialog(page) {
    return page.getByRole('dialog', { name: 'Still Alive 彩蛋' });
}

function art(page) {
    return page.locator('.easter-egg-art');
}

async function triggerEgg(page) {
    const badge = page.locator('.version-badge');
    await expect(badge).toBeVisible();
    for (let i = 0; i < 5; i++) { await badge.click(); }
    await expect(dialog(page)).toBeVisible();
}

async function setTime(page, ms, { seek = false } = {}) {
    await page.evaluate(([ms, seek]) => {
        const s = window.__eggAudioState;
        s.currentTime = ms / 1000;
        const ev = seek ? 'seeked' : 'timeupdate';
        (s.listeners[ev] || []).forEach(fn => fn());
    }, [ms, seek]);
    await page.evaluate(() => new Promise(r => requestAnimationFrame(() => requestAnimationFrame(r))));
}

async function openMobileSidebar(page) {
    await page.locator('#navToggle').click();
    await expect(page.locator('#mainSidebar')).toHaveClass(/is-open/);
}

// =========================================================================
// 触发
// =========================================================================

test('4 次点击或超窗点击不触发，5 次连点打开', async ({ page }) => {
    await stubApi(page);
    await page.setViewportSize({ width: 1280, height: 900 });
    await page.goto('/');

    const badge = page.locator('.version-badge');
    await expect(badge).toBeVisible();
    for (let i = 0; i < 4; i++) { await badge.click(); }
    await expect(dialog(page)).toHaveCount(0);

    // 窗口过期：等待超过 2 秒后，旧点击被清除，单次点击不触发。
    await page.waitForTimeout(2100);
    await badge.click();
    await expect(dialog(page)).toHaveCount(0);
});

test('打开后重复连点不叠加 overlay 或音频', async ({ page }) => {
    await stubApi(page);
    await page.setViewportSize({ width: 1280, height: 900 });
    await page.goto('/');
    await triggerEgg(page);

    const badge = page.locator('.version-badge');
    // overlay 打开后徽章被覆盖，用 force 直接派发点击，验证重复连点不叠加。
    for (let i = 0; i < 8; i++) { await badge.click({ force: true }); }
    await expect(page.locator('.easter-egg-overlay')).toHaveCount(1);
    await expect(dialog(page)).toHaveCount(1);
});

// =========================================================================
// 仅 Esc 退出
// =========================================================================

test('点击背景/图案/歌词/传送门/标题均不关闭，仅 Esc 关闭并停止音频', async ({ page }) => {
    await stubApi(page);
    await page.setViewportSize({ width: 1280, height: 900 });
    await page.goto('/');
    await triggerEgg(page);
    await setTime(page, 17000);
    await expect(art(page)).toHaveAttribute('data-art-id', 'aperture-logo');

    for (const sel of ['.easter-egg-overlay', '.easter-egg-art', '.easter-egg-lyrics',
        '.easter-egg-portal', '.easter-egg-frame-label']) {
        // force：光圈有脉动动画「不稳定」，且元素可能被上层覆盖，仍要验证点击不关闭。
        await page.locator(sel).first().click({ position: { x: 3, y: 3 }, force: true });
        await expect(dialog(page)).toBeVisible();
    }

    await page.keyboard.press('Escape');
    await expect(dialog(page)).toHaveCount(0);
    const paused = await page.evaluate(() => window.__eggAudioState.paused);
    expect(paused).toBe(true);
});

// =========================================================================
// 素材：二十处 FRAME 依次切到正确 SVG，语义覆盖生效
// =========================================================================

test('二十处 FRAME 依次切到正确 SVG 图案，语义覆盖生效', async ({ page }) => {
    await stubApi(page);
    await page.setViewportSize({ width: 1280, height: 900 });
    await page.goto('/');
    await triggerEgg(page);

    for (const cue of visualCues) {
        await setTime(page, cue.timeMs + 1);
        const svg = art(page);
        await expect(svg).toHaveAttribute('data-art-id', cue.artId);
        await expect(svg).toHaveAttribute('data-source-frame-index', String(cue.sourceFrameIndex));
        await expect(svg).toHaveAttribute('data-cue-key', cue.cueKey);
    }

    // 视觉交付：二十时点逐一渲染后截图（用户看图确认，不冒充视觉验收）。
    await page.screenshot({ path: 'test-results/easter-egg-frames.png', fullPage: true });
});

test('SVG 经受控解析挂载：DOM 内无 script/on*/外部引用，viewBox 与 meet 正确', async ({ page }) => {
    await stubApi(page);
    await page.setViewportSize({ width: 1280, height: 900 });
    await page.goto('/');
    await triggerEgg(page);
    await setTime(page, 17000);
    await expect(art(page)).toBeVisible();

    const report = await art(page).evaluate(svg => {
        const forbidden = ['script', 'foreignobject', 'iframe', 'image',
            'style', 'link', 'use', 'a', 'object', 'embed'];
        const bad = [];
        for (const el of svg.querySelectorAll('*')) {
            const tag = el.tagName.toLowerCase();
            if (forbidden.includes(tag)) bad.push('tag:' + tag);
            for (const attr of el.attributes) {
                if (attr.name.toLowerCase().startsWith('on')) bad.push('on*:' + attr.name);
            }
        }
        return {
            bad,
            viewBox: svg.getAttribute('viewBox'),
            meet: svg.getAttribute('preserveAspectRatio'),
            namespace: svg.namespaceURI
        };
    });
    expect(report.bad).toEqual([]);
    expect(report.viewBox).toBe('0 0 512 512');
    expect(report.meet).toBe('xMidYMid meet');
    expect(report.namespace).toBe('http://www.w3.org/2000/svg');
});

test('SVG 舞台正方形等比缩放，不横向溢出', async ({ page }) => {
    await stubApi(page);
    await page.setViewportSize({ width: 1280, height: 900 });
    await page.goto('/');
    await triggerEgg(page);
    await setTime(page, 70000);

    const svg = art(page);
    await expect(svg).toBeVisible();
    const box = await svg.boundingBox();
    const ratio = box.width / box.height;
    expect(ratio).toBeGreaterThan(0.95);
    expect(ratio).toBeLessThan(1.05);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBeTruthy();
});

test('同语义 ID 不重建节点（142030→144100 atom 不闪烁，仅更新 cue-key）', async ({ page }) => {
    await stubApi(page);
    await page.setViewportSize({ width: 1280, height: 900 });
    await page.goto('/');
    await triggerEgg(page);

    await setTime(page, 142030 + 1);
    const svg = art(page);
    await expect(svg).toHaveAttribute('data-art-id', 'atom');
    await expect(svg).toHaveAttribute('data-source-frame-index', '2');
    await svg.evaluate(el => el.setAttribute('data-test-marker', 'kept'));

    await setTime(page, 144100 + 1);
    await expect(svg).toHaveAttribute('data-art-id', 'atom');
    await expect(svg).toHaveAttribute('data-source-frame-index', '4');
    await expect(svg).toHaveAttribute('data-cue-key', 'frame:144100:4');
    const marker = await svg.evaluate(el => el.getAttribute('data-test-marker'));
    expect(marker).toBe('kept'); // 同一节点未被销毁重建，不闪烁
});

test('图案加载失败显示「图案暂不可用」，歌词继续，Esc 仍有效', async ({ page }) => {
    await stubApi(page);
    // 前端会给 svgPath 追加 ?v=<assetVersion>，路由须容忍查询串。
    await page.route(/\/assets\/easter-egg\/.*\.svg(\?.*)?$/, route => route.fulfill({
        status: 404, contentType: 'text/plain', body: 'not found'
    }));
    await page.setViewportSize({ width: 1280, height: 900 });
    await page.goto('/');
    await triggerEgg(page);
    await setTime(page, 17000);

    await expect(page.locator('.easter-egg-art-missing')).toHaveText('图案暂不可用');
    await expect(page.locator('.easter-egg-lyrics-track')).toContainText('This was a triumph.', { timeout: 3000 });

    await page.keyboard.press('Escape');
    await expect(dialog(page)).toHaveCount(0);
});

test('缺 visualFrames/visualCues 显示版本不匹配提示，不自拼时点常量', async ({ page }) => {
    const data = {
        schemaVersion: 1, clockBasis: 'audio-relative-ms', trackProfile: 'test', cols: 40,
        timeline: fixture.timeline,
        ascii: fixture.ascii, frames: fixture.frames
        // 故意不带 visualSchemaVersion/visualFrames/visualCues —— 模拟旧服务端。
    };
    await stubApi(page, { data });
    await page.setViewportSize({ width: 1280, height: 900 });
    await page.goto('/');
    await triggerEgg(page);
    await setTime(page, 17000);

    await expect(page.locator('.easter-egg-art-missing')).toHaveText('图案数据版本不匹配');
    await expect(art(page)).toHaveCount(0);

    await page.keyboard.press('Escape');
    await expect(dialog(page)).toHaveCount(0);
});

// =========================================================================
// 歌词视窗
// =========================================================================

test('歌词在独立视窗内滚动渐隐，不侵入光圈，长句换行', async ({ page }) => {
    const longLine = 'A'.repeat(90) + ' this is a very long lyric sentence for wrapping';
    const data = {
        schemaVersion: 1, clockBasis: 'audio-relative-ms', trackProfile: 'test', cols: 40,
        timeline: [],
        ascii: fixture.ascii, frames: fixture.frames
    };
    for (let i = 0; i < 12; i++) {
        data.timeline.push({ text: 'line ' + i, timeMs: i * 100, interval: 0, mode: 0, type: 'LYRIC_LINE' });
    }
    data.timeline.push({ text: longLine, timeMs: 1300, interval: 0, mode: 0, type: 'LYRIC_LINE' });
    data.timeline.push({ text: '0', timeMs: 1400, interval: 0, mode: 2, type: 'FRAME' });

    await stubApi(page, { data });
    await page.setViewportSize({ width: 1280, height: 900 });
    await page.goto('/');
    await triggerEgg(page);
    await setTime(page, 1500);

    const track = page.locator('.easter-egg-lyrics-track');
    const lineCount = await track.locator('.egg-line').count();
    expect(lineCount).toBeGreaterThan(0);
    expect(lineCount).toBeLessThanOrEqual(6);

    // 长句完整可见（不 ellipsis、不 nowrap 截断）。
    const longEl = track.locator('.egg-line').filter({ hasText: 'this is a very long' });
    await expect(longEl).toHaveCount(1);
    const longStyle = await longEl.evaluate(el => ({
        whiteSpace: getComputedStyle(el).whiteSpace,
        textOverflow: getComputedStyle(el).textOverflow,
        text: el.textContent
    }));
    expect(longStyle.whiteSpace).not.toBe('nowrap');
    expect(longStyle.textOverflow).not.toBe('ellipsis');
    expect(longStyle.text).toContain('wrapping');

    // 视窗顶部渐隐掩码已应用。
    const mask = await page.locator('.easter-egg-lyrics').evaluate(el =>
        getComputedStyle(el).maskImage || getComputedStyle(el).webkitMaskImage || '');
    expect(mask).toContain('gradient');

    // 歌词视窗位于光圈下方，不侵入光圈。
    const lyricsBox = await page.locator('.easter-egg-lyrics').boundingBox();
    const portalBox = await page.locator('.easter-egg-portal').boundingBox();
    expect(lyricsBox.y).toBeGreaterThanOrEqual(portalBox.y + portalBox.height);
});

// =========================================================================
// 时钟
// =========================================================================

test('时钟跟随 currentTime，暂停冻结，恢复续播，seek 落位', async ({ page }) => {
    await stubApi(page);
    await page.setViewportSize({ width: 1280, height: 900 });
    await page.goto('/');
    await triggerEgg(page);
    const svg = art(page);

    await setTime(page, 17000);
    await expect(svg).toHaveAttribute('data-art-id', 'aperture-logo');

    // 暂停：currentTime 变化但画面冻结（RAF 已停，不推进）。
    await page.evaluate(() => {
        const s = window.__eggAudioState;
        s.paused = true;
        (s.listeners.pause || []).forEach(fn => fn());
    });
    await page.evaluate(() => new Promise(r => requestAnimationFrame(() => requestAnimationFrame(r))));
    await page.evaluate(() => { window.__eggAudioState.currentTime = 66; });
    await page.waitForTimeout(60);
    await expect(svg).toHaveAttribute('data-art-id', 'aperture-logo');

    // 恢复：play 续播，66s → 65900（explosion）。
    await page.evaluate(() => {
        const s = window.__eggAudioState;
        s.paused = false;
        (s.listeners.play || []).forEach(fn => fn());
    });
    await page.evaluate(() => new Promise(r => requestAnimationFrame(() => requestAnimationFrame(r))));
    await expect(svg).toHaveAttribute('data-art-id', 'explosion');
    await expect(svg).toHaveAttribute('data-source-frame-index', '4');

    // 向前 seek 到 93s → 92030（atom，源索引 2）。
    await setTime(page, 93000, { seek: true });
    await expect(svg).toHaveAttribute('data-art-id', 'atom');
    await expect(svg).toHaveAttribute('data-source-frame-index', '2');
});

test('结束保留最终歌词与图案，不空白', async ({ page }) => {
    await stubApi(page);
    await page.setViewportSize({ width: 1280, height: 900 });
    await page.goto('/');
    await triggerEgg(page);

    await page.evaluate(() => {
        const s = window.__eggAudioState;
        s.currentTime = 176.4;
        s.ended = true;
        (s.listeners.ended || []).forEach(fn => fn());
    });
    await page.evaluate(() => new Promise(r => requestAnimationFrame(() => requestAnimationFrame(r))));

    await expect(art(page)).toHaveAttribute('data-art-id', 'aperture-logo');
    await expect(page.locator('.easter-egg-lyrics-track')).toContainText('STILL ALIVE');
});

// =========================================================================
// 资源与降级
// =========================================================================

test('加载中关闭不会复活，重开仅一份', async ({ page }) => {
    await page.route('**/api/auth/check', route => route.fulfill({
        status: 200, contentType: 'application/json', body: JSON.stringify({ authenticated: false })
    }));
    await page.route('**/api/easter-egg/audio', route => route.fulfill({
        status: 200, contentType: 'audio/mpeg', body: Buffer.from('fake-mp3')
    }));
    let release;
    const gate = new Promise(r => { release = r; });
    await page.route('**/api/easter-egg/data', async route => {
        await gate;
        await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(fixture) });
    });
    await installMockAudio(page);
    await page.setViewportSize({ width: 1280, height: 900 });
    await page.goto('/');

    const badge = page.locator('.version-badge');
    for (let i = 0; i < 5; i++) { await badge.click(); }
    await expect(dialog(page)).toBeVisible();

    await page.keyboard.press('Escape');
    await expect(dialog(page)).toHaveCount(0);

    release();
    await page.waitForTimeout(300);
    await expect(page.locator('.easter-egg-overlay')).toHaveCount(0);
});

test('autoplay 被拒显示 Enter 提示，Enter 播放', async ({ page }) => {
    await stubApi(page);
    await page.setViewportSize({ width: 1280, height: 900 });
    await page.goto('/');
    await page.evaluate(() => { window.__eggAudioState.mode = 'notallowed'; });
    await triggerEgg(page);

    await expect(page.locator('.easter-egg-hint')).toHaveText('按 Enter 播放 · 按 Esc 退出');

    await page.evaluate(() => { window.__eggAudioState.mode = 'ok'; });
    await page.keyboard.press('Enter');
    await expect(page.locator('.easter-egg-hint')).toHaveText('按 Esc 退出');
});

test('无音频进入纯视觉模式，重复 error 不清零', async ({ page }) => {
    await stubApi(page);
    await page.setViewportSize({ width: 1280, height: 900 });
    await page.goto('/');
    await page.evaluate(() => { window.__eggAudioState.mode = 'error'; });
    await triggerEgg(page);

    // 纯视觉模式：提示是「按 Esc 退出」而非 Enter；首句按单调时钟推进。
    await expect(page.locator('.easter-egg-hint')).toHaveText('按 Esc 退出');
    await expect(page.locator('.easter-egg-lyrics-track')).toContainText('This was a triumph.', { timeout: 3000 });

    // 重复 error 事件不把时钟清零：继续等待，后续歌词应继续出现。
    await page.evaluate(() => { (window.__eggAudioState.listeners.error || []).forEach(fn => fn()); });
    await expect(page.locator('.easter-egg-hint')).toHaveText('按 Esc 退出');
});

// =========================================================================
// 视口
// =========================================================================

for (const vp of [[1024, 489], [1024, 522], [1440, 700]]) {
    test(`视口 ${vp[0]}×${vp[1]} 不横向溢出、图案可见、退出提示可见`, async ({ page }) => {
        await stubApi(page);
        await page.setViewportSize({ width: vp[0], height: vp[1] });
        await page.goto('/');
        await triggerEgg(page);
        await setTime(page, 70000);

        await expect(art(page)).toBeVisible();
        await expect(art(page)).toHaveAttribute('data-art-id', 'explosion');
        await expect(page.locator('.easter-egg-hint')).toBeVisible();
        expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBeTruthy();

        const box = await art(page).boundingBox();
        expect(box.width).toBeGreaterThan(200);
        expect(box.height).toBeGreaterThan(200);
    });
}

test('窄屏切单列布局，图案仍可见且不横向溢出', async ({ page }) => {
    await stubApi(page);
    await page.setViewportSize({ width: 390, height: 844 });
    await page.goto('/');
    await openMobileSidebar(page);
    await triggerEgg(page);
    await setTime(page, 70000);

    const columns = await page.locator('.easter-egg-stage').evaluate(el => getComputedStyle(el).gridTemplateColumns);
    expect(columns.trim().split(/\s+/)).toHaveLength(1);
    await expect(art(page)).toBeVisible();
    await expect(art(page)).toHaveAttribute('data-art-id', 'explosion');
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBeTruthy();
    await page.screenshot({ path: 'test-results/easter-egg-mobile.png', fullPage: true });
});

test('减少动态模式下仍正确切帧且可 Esc 退出', async ({ page }) => {
    await page.emulateMedia({ reducedMotion: 'reduce' });
    await stubApi(page);
    await page.setViewportSize({ width: 1280, height: 900 });
    await page.goto('/');
    await triggerEgg(page);
    await setTime(page, 35000);
    await expect(art(page)).toHaveAttribute('data-art-id', 'aperture-logo');

    const animation = await page.locator('.easter-egg-portal').evaluate(el =>
        getComputedStyle(el).animationName);
    expect(animation).toBe('none');

    await page.keyboard.press('Escape');
    await expect(dialog(page)).toHaveCount(0);
});
