const { test, expect } = require('@playwright/test');

async function start(page) {
    const errors = [];
    page.on('pageerror', (error) => errors.push(error.message));
    await page.addInitScript(() => {
        localStorage.setItem('deskApiBase', location.origin);
        window.glaDOS = {
            platform: 'darwin',
            getPrefs: async () => ({ prefs: { theme: 'dark', onboardingDone: true, notifications: {} } }),
            getAuthStatus: async () => ({ authenticated: true, authEnabled: false }),
            getBackendStatus: async () => ({ state: 'running' }),
            previewFile: async (payload) => { window.__previewPayload = payload; return { ok: true }; },
            onPrefsChanged() {}, onBackendStateChange() {}, onWindowFocus() {}, onDeepLink() {}, rendererReady() {},
        };
    });
    await page.route('**/api/**', async (route) => {
        const uri = decodeURIComponent(new URL(route.request().url()).pathname);
        const data = {
            '/api/sessions': [{ key: 'web:main', metadata: { title: '活动折叠测试' } }],
            '/api/sessions/web:main': [],
            '/api/models': [{ name: 'demo', authorized: true }],
            '/api/config/model': { model: 'demo' },
            '/api/config/agent': { workspace: '/Users/test/backend-default' },
            '/api/workspace/summary': { exists: true, workspacePath: '/Users/test/project', fileCount: 0, totalBytes: 0, recentFiles: [] },
            '/api/subagents': [],
            '/api/security/approvals': [],
            '/api/agents': { agents: [] },
        }[uri] || {};
        await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(data) });
    });
    await page.goto('/#chat?session=web%3Amain');
    await expect(page.locator('.chat-sess')).toHaveCount(1);
    page.activityErrors = errors;
}

test.afterEach(async ({ page }) => expect(page.activityErrors || []).toEqual([]));

test('more than five tool records collapse to the latest record and keep refreshing it', async ({ page }) => {
    await start(page);
    const initial = await page.evaluate(() => {
        const model = Desk.chatParts.activity.newModel();
        for (let i = 0; i < 6; i += 1) {
            Desk.chatParts.activity.applyEvent(model, { type: 'TOOL_START', activityId: `tool-${i}`, tool: `exec_${i}`, timestamp: 1000 + i });
            Desk.chatParts.activity.applyEvent(model, { type: 'TOOL_END', activityId: `tool-${i}`, tool: `exec_${i}`, success: true, timestamp: 1100 + i });
        }
        const panel = Desk.chatParts.activity.createPanel();
        panel.el.dataset.test = 'activity-collapse';
        document.body.append(panel.el);
        panel.renderNow(model, { busy: false });
        window.activityCollapseModel = model;
        window.activityCollapsePanel = panel;
        const root = panel.el;
        return {
            rows: root.querySelectorAll('[data-role="tools"] .chat-act-item').length,
            latest: root.querySelector('[data-role="tools"] [data-tool-name]')?.dataset.toolName,
            timeline: root.querySelectorAll('[data-role="tools"] .chat-timeline-dot').length,
            hint: root.querySelector('.chat-act-collapse')?.textContent,
        };
    });
    const panel = page.locator('[data-test="activity-collapse"]');
    expect(initial.rows).toBe(1);
    expect(initial.latest).toBe('exec_5');
    expect(initial.timeline).toBe(1);
    expect(initial.hint).toContain('已折叠 5 条较早记录');

    await page.evaluate(() => {
        const model = window.activityCollapseModel;
        Desk.chatParts.activity.applyEvent(model, { type: 'TOOL_START', activityId: 'tool-6', tool: 'edit_file', timestamp: 2000 });
        window.activityCollapsePanel.renderNow(model, { busy: true });
    });
    await expect(panel.locator('[data-role="tools"] .chat-act-item')).toHaveCount(1);
    await expect(panel.locator('[data-role="tools"] [data-tool-name="edit_file"]')).toHaveAttribute('data-tool-status', 'running');

    await page.evaluate(() => {
        const model = window.activityCollapseModel;
        Desk.chatParts.activity.applyEvent(model, { type: 'TOOL_END', activityId: 'tool-6', tool: 'edit_file', success: false, timestamp: 2250 });
        window.activityCollapsePanel.renderNow(model, { busy: false });
    });
    await expect(panel.locator('[data-role="tools"] [data-tool-name="edit_file"]')).toHaveAttribute('data-tool-status', 'fail');

    await panel.locator('.chat-act-collapse').click();
    await expect(panel.locator('[data-role="tools"] .chat-act-item')).toHaveCount(7);
    await expect(panel.locator('.chat-act-collapse')).toContainText('收起较早记录');
    await panel.locator('.chat-act-collapse').click();
    await expect(panel.locator('[data-role="tools"] .chat-act-item')).toHaveCount(1);
    await expect(panel.locator('[data-role="tools"] [data-tool-name="edit_file"]')).toHaveAttribute('data-tool-status', 'fail');
});

test('activity sections auto-collapse around the latest section while manual expansion stays open', async ({ page }) => {
    await start(page);
    await page.evaluate(() => {
        const model = Desk.chatParts.activity.newModel();
        Desk.chatParts.activity.applyEvent(model, { type: 'TOOL_START', activityId: 'tool-1', tool: 'write_file', args: { path: 'src/app.js', content: 'x' }, timestamp: 1000 });
        Desk.chatParts.activity.applyEvent(model, { type: 'TOOL_END', activityId: 'tool-1', tool: 'write_file', success: true, timestamp: 1100 });
        Desk.chatParts.activity.applyEvent(model, { type: 'SUBAGENT_START', taskId: 'sub-1', label: '检查实现', timestamp: 1200 });
        const panel = Desk.chatParts.activity.createPanel();
        panel.el.dataset.test = 'activity-sections';
        panel.el.style.height = '180px';
        panel.el.style.width = '320px';
        document.body.append(panel.el);
        panel.renderNow(model, { busy: true });
        window.activitySectionsModel = model;
        window.activitySectionsPanel = panel;
    });

    const panel = page.locator('[data-test="activity-sections"]');
    await expect.poll(() => page.evaluate(() => ({
        tools: window.activitySectionsModel.sectionState.tools.expanded,
        files: window.activitySectionsModel.sectionState.files.expanded,
        subagents: window.activitySectionsModel.sectionState.subagents.expanded,
    }))).toEqual({ tools: false, files: false, subagents: true });

    await panel.locator('[data-activity-section="tools"] .chat-act-sec-toggle').click();
    await expect.poll(() => page.evaluate(() => window.activitySectionsModel.sectionState.tools)).toEqual({ expanded: true, manual: true });

    await page.evaluate(() => {
        Desk.chatParts.activity.applyEvent(window.activitySectionsModel, { type: 'SUBAGENT_CONTENT', taskId: 'sub-1', phase: '再次检查', timestamp: 1300 });
        window.activitySectionsPanel.renderNow(window.activitySectionsModel, { busy: true });
    });
    await expect(panel.locator('[data-activity-section="tools"] .chat-act-sec-toggle')).toHaveAttribute('aria-expanded', 'true');
});


test('file activity exposes Electron preview and modification comparison actions', async ({ page }) => {
    await start(page);
    await page.evaluate(() => {
        const model = Desk.chatParts.activity.newModel();
        Desk.chatParts.activity.applyEvent(model, {
            type: 'TOOL_START', activityId: 'edit-1', tool: 'edit_file',
            args: { path: 'src/app.md', old_text: '# old', new_text: '# new' }, timestamp: 1000,
        });
        Desk.chatParts.activity.applyEvent(model, { type: 'TOOL_END', activityId: 'edit-1', tool: 'edit_file', success: true, timestamp: 1100 });
        const panel = Desk.chatParts.activity.createPanel();
        panel.el.dataset.test = 'file-actions';
        document.body.append(panel.el);
        panel.setWorkspaceContext('web:main');
        panel.renderNow(model, { busy: false });
    });
    const panel = page.locator('[data-test="file-actions"]');
    await expect(panel.getByRole('button', { name: '预览' })).toBeVisible();
    await expect(panel.getByRole('button', { name: '修改对比' })).toBeVisible();
    await panel.getByRole('button', { name: '修改对比' }).click();
    await expect(panel.locator('.chat-diff')).toBeVisible();
});

test('file activity preview passes current and default workspace roots', async ({ page }) => {
    await start(page);
    await page.evaluate(() => {
        Desk.state.prefs.defaultWorkspacePath = '/Users/test/default';
        window.__previewCalls = [];
        Desk.workspace.previewPath = (...args) => {
            window.__previewCalls.push(args);
            return Promise.resolve({ ok: true });
        };
        const model = Desk.chatParts.activity.newModel();
        Desk.chatParts.activity.applyEvent(model, {
            type: 'TOOL_START', activityId: 'edit-default', tool: 'edit_file',
            args: { path: '/Users/test/default/src/app.md', old_text: '# old', new_text: '# new' }, timestamp: 1000,
        });
        Desk.chatParts.activity.applyEvent(model, { type: 'TOOL_END', activityId: 'edit-default', tool: 'edit_file', success: true, timestamp: 1100 });
        const panel = Desk.chatParts.activity.createPanel();
        panel.el.dataset.test = 'default-root-file-actions';
        document.body.append(panel.el);
        panel.setWorkspaceContext('web:main');
        panel.renderNow(model, { busy: false });
    });
    const panel = page.locator('[data-test="default-root-file-actions"]');
    await panel.getByRole('button', { name: '预览' }).click();
    await expect.poll(() => page.evaluate(() => window.__previewCalls.map(([path, key, root, alternate]) => ({
        path, key, root, alternate,
    })))).toEqual([{
        path: '/Users/test/default/src/app.md',
        key: 'web:main',
        root: '/Users/test/project',
        alternate: [
            { path: '/Users/test/default', sessionKey: '' },
            { path: '/Users/test/backend-default', sessionKey: '' },
        ],
    }]);
});

test('more than five file changes collapse to the latest change and keep refreshing it', async ({ page }) => {
    await start(page);
    const initial = await page.evaluate(() => {
        const model = Desk.chatParts.activity.newModel();
        for (let i = 0; i < 6; i += 1) {
            Desk.chatParts.activity.applyEvent(model, {
                type: 'TOOL_START', activityId: `edit-${i}`, tool: 'edit_file',
                args: { path: `src/file-${i}.js`, old_text: 'old', new_text: 'new' }, timestamp: 1000 + i,
            });
            Desk.chatParts.activity.applyEvent(model, { type: 'TOOL_END', activityId: `edit-${i}`, tool: 'edit_file', success: true, timestamp: 1100 + i });
        }
        const panel = Desk.chatParts.activity.createPanel();
        panel.el.dataset.test = 'file-collapse';
        document.body.append(panel.el);
        panel.renderNow(model, { busy: false });
        window.fileCollapseModel = model;
        window.fileCollapsePanel = panel;
        const root = panel.el;
        return {
            rows: root.querySelectorAll('[data-role="files"] .chat-act-item').length,
            latest: root.querySelector('[data-role="files"] [data-file-path]')?.dataset.filePath,
            hint: root.querySelector('[data-activity-section="files"] .chat-act-collapse')?.textContent,
        };
    });
    const panel = page.locator('[data-test="file-collapse"]');
    expect(initial.rows).toBe(1);
    expect(initial.latest).toBe('src/file-5.js');
    expect(initial.hint).toContain('已折叠 5 条较早变更');

    // 折叠态下新变更到达：仍只显示一条，且自动切到最新的那条
    await page.evaluate(() => {
        const model = window.fileCollapseModel;
        Desk.chatParts.activity.applyEvent(model, {
            type: 'TOOL_START', activityId: 'write-6', tool: 'write_file',
            args: { path: 'src/newest.js', content: 'x' }, timestamp: 2000,
        });
        window.fileCollapsePanel.renderNow(model, { busy: true });
    });
    await expect(panel.locator('[data-role="files"] .chat-act-item')).toHaveCount(1);
    await expect(panel.locator('[data-role="files"] [data-file-path="src/newest.js"]')).toHaveCount(1);

    await panel.locator('[data-activity-section="files"] .chat-act-collapse').click();
    await expect(panel.locator('[data-role="files"] .chat-act-item')).toHaveCount(7);
    await expect(panel.locator('[data-activity-section="files"] .chat-act-collapse')).toContainText('收起较早变更');

    // 手动展开后，新变更不再被折叠
    await page.evaluate(() => {
        const model = window.fileCollapseModel;
        Desk.chatParts.activity.applyEvent(model, {
            type: 'TOOL_START', activityId: 'write-7', tool: 'write_file',
            args: { path: 'src/newest2.js', content: 'y' }, timestamp: 3000,
        });
        window.fileCollapsePanel.renderNow(model, { busy: true });
    });
    await expect(panel.locator('[data-role="files"] .chat-act-item')).toHaveCount(8);
});
