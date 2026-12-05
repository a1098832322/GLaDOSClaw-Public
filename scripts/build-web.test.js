const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { execFileSync } = require('node:child_process');

function fixture(t) {
    const root = fs.mkdtempSync(path.join(os.tmpdir(), 'glados-web-build-'));
    t.after(() => fs.rmSync(root, { recursive: true, force: true }));
    const source = path.join(root, 'src/main/resources/web');
    const output = path.join(root, 'target/classes/web');
    fs.mkdirSync(path.join(source, 'js'), { recursive: true });
    fs.mkdirSync(path.join(source, 'css'), { recursive: true });
    fs.mkdirSync(path.join(root, 'scripts'));
    fs.copyFileSync(path.join(__dirname, 'build-web.js'), path.join(root, 'scripts/build-web.js'));
    fs.writeFileSync(path.join(source, 'index.html'), '<html><head><link rel="stylesheet" href="/css/base.css"><script defer src="js/app.js"></script></head><body>v@project.version@</body></html>');
    fs.writeFileSync(path.join(source, 'js/app.js'), 'window.example = 1;');
    fs.writeFileSync(path.join(source, 'css/base.css'), 'body { color: red; }');
    const setVersion = version => fs.writeFileSync(path.join(root, 'pom.xml'), `<project><artifactId>glados-claw</artifactId><version>${version}</version></project>`);
    setVersion('3.0.1-beta.1');
    return {
        source, output, setVersion,
        build: () => execFileSync(process.execPath, [path.join(root, 'scripts/build-web.js')], {
            encoding: 'utf8', env: { ...process.env, NODE_PATH: path.resolve(__dirname, '../node_modules') },
        }),
        html: () => fs.readFileSync(path.join(output, 'index.html'), 'utf8'),
    };
}

test('production entry is rebuilt after Maven overwrites it, even when sources are unchanged', t => {
    const f = fixture(t);
    f.build();
    assert.match(f.html(), /v3\.0\.1-beta\.1/);
    assert.match(f.html(), /core-bundle\.min\.[a-f0-9]{8}\.js/);
    assert.match(f.html(), /bundle\.min\.[a-f0-9]{8}\.css/);
    assert.match(f.build(), /assets fresh/);
    fs.copyFileSync(path.join(f.source, 'index.html'), path.join(f.output, 'index.html'));
    assert.doesNotMatch(f.build(), /assets fresh/);
    assert.match(f.html(), /core-bundle\.min\.[a-f0-9]{8}\.js/);
    assert.doesNotMatch(f.html(), /@project\.version@/);
});

test('version changes and missing generated assets invalidate the production cache', t => {
    const f = fixture(t);
    f.build();
    f.setVersion('3.0.1-beta.2');
    assert.doesNotMatch(f.build(), /assets fresh/);
    assert.match(f.html(), /v3\.0\.1-beta\.2/);
    const manifest = JSON.parse(fs.readFileSync(path.join(f.output, 'asset-build-manifest.json')));
    const bundle = path.join(f.output, manifest.mapping.__core_bundle__);
    fs.unlinkSync(bundle);
    assert.doesNotMatch(f.build(), /assets fresh/);
    assert.ok(fs.existsSync(bundle));
});
