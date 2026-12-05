# 浏览器 E2E 指南（按需读取）

针对 Playwright/Jest 类浏览器测试的常见问题，按项目实际情况裁剪。

## 选择器优先级

1. `getByTestId` / `data-testid`（最稳定）。
2. role + 可访问名称：`getByRole('button', { name: '启用' })`。
3. 文本定位（界面文案稳定时）。
4. CSS 选择器：仅作兜底，布局重排即失效。

避免依赖：class 名中的样式哈希、nth-child 位置、自动生成的 id。

## 等待策略

- 用 `waitForSelector` / `expect(locator).toBeVisible` 等条件等待。
- 禁止固定 `sleep(n)`：在慢机器上依然不稳，快机器上浪费时间。
- 断言网络结果时等待具体响应或状态标记，而不是等"差不多"。

## 已知环境坑（本项目实测）

- 页面定时轮询会重建 DOM：测试注入元素或点击前先停轮询，否则事件绑定丢失。
- 并行 worker 共享同一输出目录（test-results）会造成假失败：改单进程或分目录。
- 用例不要依赖真实登录态与真实配置文件：用夹具或临时环境变量。

## 失败产物

- 失败时保留截图与 trace：`page.screenshot`、Playwright `--trace on`。
- 报告里给出：失败用例名、断言差异、截图路径、重跑结果（区分回归/偶发）。
