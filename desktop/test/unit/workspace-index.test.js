const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const os = require('node:os');
const path = require('node:path');
const { WorkspaceIndex } = require('../../main/workspace-index');

async function tempWorkspace() {
    return fs.mkdtemp(path.join(os.tmpdir(), 'glados-workspace-index-'));
}

test('工作空间索引增量刷新会检查未变根目录下的子目录新增文件', async (t) => {
    const root = await tempWorkspace();
    const nested = path.join(root, 'docs', 'nested');
    await fs.mkdir(nested, { recursive: true });
    await fs.writeFile(path.join(nested, 'existing.md'), 'old');

    const index = new WorkspaceIndex();
    t.after(async () => {
        index.dispose();
        await fs.rm(root, { recursive: true, force: true });
    });

    const initial = await index.search(root, 'existing', 60);
    assert.ok(initial.items.some((item) => item.rel === 'docs/nested/existing.md'));

    await fs.writeFile(path.join(nested, 'new-child.md'), 'new');
    await index.invalidate(root);

    const refreshed = await index.search(root, 'new-child', 60);
    assert.ok(refreshed.items.some((item) => item.rel === 'docs/nested/new-child.md'));
    assert.equal((await index.status(root)).dirCount, 3);
});

test('旧索引 schema 会在搜索时重建，避免继续使用历史不完整条目', async (t) => {
    const root = await tempWorkspace();
    await fs.mkdir(path.join(root, 'sub'), { recursive: true });
    await fs.writeFile(path.join(root, 'sub', 'nested.md'), 'nested');
    await fs.mkdir(path.join(root, '.gladosclaw'), { recursive: true });
    await fs.writeFile(path.join(root, '.gladosclaw', 'workspace-index.json'), JSON.stringify({ schema: 1 }));

    const index = new WorkspaceIndex();
    t.after(async () => {
        index.dispose();
        await fs.rm(root, { recursive: true, force: true });
    });

    const result = await index.search(root, 'nested', 60);
    assert.ok(result.items.some((item) => item.rel === 'sub/nested.md'));
    const persisted = JSON.parse(await fs.readFile(path.join(root, '.gladosclaw', 'workspace-index.json'), 'utf8'));
    assert.equal(persisted.schema, 2);
});
