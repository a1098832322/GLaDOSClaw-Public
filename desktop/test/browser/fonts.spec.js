const { test, expect } = require('@playwright/test');

for (const view of ['boot.html', 'login.html', 'chat-export.html']) {
    test(`${view} renders Chinese and Latin text with the bundled font at each UI weight`, async ({ page, context }) => {
        const errors = [];
        page.on('pageerror', error => errors.push(error.message));
        await page.addInitScript(() => {
            window.glaDOS = {
                onBackendStateChange() {},
                getBackendStatus: async () => ({ state: 'starting' }),
                getAuthCapabilities: async () => ({ canRemember: true }),
            };
        });
        await page.goto('/' + view);
        if (view === 'chat-export.html') {
            await page.evaluate(() => window.renderChatExport({ title: '跨平台字体导出 GLaDOS', messages: [
                { role: 'assistant', content: '正文 Regular **加粗 Bold** 中文 ABC 123', attachments: [] },
            ], assets: {} }));
        }
        // Probe actual Chromium glyph selection. A matching CSS family alone can still hide a CSP failure or fallback.
        await page.evaluate(async () => {
            for (const weight of [400, 500, 700, 800]) {
                const probe = document.createElement('span');
                probe.dataset.fontProbe = String(weight);
                probe.style.fontWeight = String(weight);
                probe.textContent = '主对话 设置 审批 ABC abc 0123，。';
                document.body.appendChild(probe);
            }
            await document.fonts.ready;
        });
        const cdp = await context.newCDPSession(page);
        await cdp.send('DOM.enable');
        await cdp.send('CSS.enable');
        try {
            const { root } = await cdp.send('DOM.getDocument');
            for (const weight of [400, 500, 700, 800]) {
                const { nodeId } = await cdp.send('DOM.querySelector', { nodeId: root.nodeId, selector: `[data-font-probe="${weight}"]` });
                const { fonts } = await cdp.send('CSS.getPlatformFontsForNode', { nodeId });
                expect(fonts.length).toBeGreaterThan(0);
                expect(fonts.every(font => font.isCustomFont && font.familyName.startsWith('HarmonyOS Sans SC'))).toBe(true);
            }
        } finally { await cdp.detach(); }
        expect(errors).toEqual([]);
    });
}
