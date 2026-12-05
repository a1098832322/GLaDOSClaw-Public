# GLaDOS 桌宠组件

`engine.json` 与 `engine.js` 是桌宠渲染引擎的开发输入，不会被 Electron 基础包自动打入。开发或发布时，把这两个文件和皮肤包一起作为受管 DLC 导入。

引擎入口必须导出 `window.petEngine`，并提供：

- `handshake()`，返回 `engineId`、`engineVersion`、`bridgeVersion` 和能力列表。
- `mount(container, safeAssets, presentation)`，只接收宿主传入的已验证皮肤和受限资源读取函数。
- `setPresentation(snapshot)`、`play(actionKey)`、`unmount()`。

皮肤包只允许 `skin.json`、PNG/WebP 图集、预览图和许可证。引擎包不应包含 Electron 主进程代码、preload、安装脚本或远程依赖。
