// GLaDOS Desktop - 单实例锁（DSK-23）
//
// 职责：
//   1. 保证同一时间只有一个 App 实例（不产生第二个后端 sidecar）
//   2. 二次启动时聚焦已有窗口，并把命令行里的 glados:// 深链接转发给已运行实例

const { app } = require('electron');

/**
 * 尝试获取单实例锁。失败（已有实例在跑）时立即 quit。
 *
 * @param {(argv: string[]) => void} onSecondInstance 二次启动回调
 * @returns {boolean} 是否成功获取锁（未获取则 App 已 quit，调用方应停止初始化）
 */
function ensureSingleInstance(onSecondInstance) {
    const gotLock = app.requestSingleInstanceLock();
    if (!gotLock) {
        app.quit();
        return false;
    }
    app.on('second-instance', (_event, argv) => {
        onSecondInstance(Array.isArray(argv) ? argv : []);
    });
    return true;
}

module.exports = { ensureSingleInstance };
