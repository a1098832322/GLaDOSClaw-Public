const test = require('node:test');
const assert = require('node:assert/strict');
const os = require('node:os');
const path = require('node:path');
const { pathToFileURL } = require('node:url');
const { localFilePath } = require('../../main/external-links');

test('localFilePath：解析本机 file URL，拒绝远程主机和其他协议', () => {
    const localPath = path.join(os.tmpdir(), 'answer page.html');
    const localUrl = pathToFileURL(localPath).href;
    const localhostUrl = localUrl.replace(/^file:\/\/\//, 'file://localhost/');

    assert.equal(localFilePath(localUrl), localPath);
    assert.equal(localFilePath(localhostUrl), localPath);
    assert.equal(localFilePath('file://other-host/share/answer.html'), null);
    assert.equal(localFilePath('https://example.com/answer.html'), null);
    assert.equal(localFilePath('javascript:alert(1)'), null);
    assert.equal(localFilePath('file:///%zz'), null);
});
