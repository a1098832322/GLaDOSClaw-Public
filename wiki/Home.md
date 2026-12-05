# GLaDOS Claw Wiki

GLaDOS Claw 是一个 Java 17 的个人 Agent 运行时。它提供 CLI、Web 控制台和插件渠道入口，并把模型调用、工具、会话、团队协作与执行审计组织在同一工作空间中。

当前版本：`2.6.1`。配置默认位于 `~/.glados/config.json`，默认工作空间是 `~/.glados/workspace`。

## 最短路径

```bash
mvn package
java -jar target/glados-claw-2.6.1.jar onboard
# 编辑 ~/.glados/config.json，填写 providers 和模型映射
java -jar target/glados-claw-2.6.1.jar agent "你好"
```

需要 Web 控制台、定时任务或插件渠道时，启动 `gateway`。默认控制台使用网关端口加 1，即 `http://127.0.0.1:10087`；实际端口以启动日志为准。

## 代码导航

| 关注点 | 包 |
| --- | --- |
| 入口与装配 | `cli`、`agent`、`bus` |
| 配置与运行环境 | `config`、`security`、`runtime` |
| 工具和外部能力 | `tools`、`mcp`、`plugin`、`skills` |
| 协同执行 | `collaboration`、`multiagent`、`harness` |
| HTTP 界面 | `web`、`channels` |
