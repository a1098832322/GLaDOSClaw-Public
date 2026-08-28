# GLaDOS Claw 用户指南

本指南由 [Wiki 侧边栏](wiki/_Sidebar.md) 和 [Wiki 首页](wiki/Home.md) 汇总生成。详细说明请通过下方索引进入对应页面。

## 索引

- [首页](wiki/Home.md)
- 入门
  - [项目概览](wiki/01-项目概览.md)
  - [整体架构](wiki/02-整体架构.md)
  - [快速开始](wiki/03-快速开始.md)
  - [配置指南](wiki/04-配置指南.md)
  - [CLI 命令](wiki/05-命令行参考.md)
- 核心运行时
  - [Agent 引擎](wiki/06-智能体引擎.md)
  - [消息与渠道](wiki/07-消息总线与渠道.md)
  - [LLM Provider](wiki/08-大语言模型提供商.md)
  - [工具系统](wiki/09-工具系统.md)
  - [MCP](wiki/10-MCP集成.md)
  - [会话与记忆](wiki/15-会话与记忆.md)
- 高级能力
  - [多智能体协同](wiki/11-多智能体协同.md)
  - [自我进化](wiki/12-自我进化.md)
  - [Skills](wiki/13-技能系统.md)
  - [定时与心跳](wiki/14-定时任务与心跳.md)
  - [安全与沙箱](wiki/16-安全与沙箱.md)
  - [Web 控制台](wiki/17-Web控制台.md)
  - [语音转写](wiki/18-语音转写.md)
  - [Hooks](wiki/19-钩子系统.md)
- 开发与支持
  - [扩展开发](wiki/20-扩展开发.md)
  - [FAQ](wiki/21-常见问题与排障.md)

---

## 正文

GLaDOS Claw 是一个 Java 17 的个人 Agent 运行时。它提供 CLI、Web 控制台和插件渠道入口，并把模型调用、工具、会话、团队协作与执行审计组织在同一工作空间中。

当前版本：`2.4.2`。配置默认位于 `~/.glados/config.json`，默认工作空间是 `~/.glados/workspace`。

### 最短路径

```bash
mvn package
java -jar target/glados-claw-2.4.2.jar onboard
# 编辑 ~/.glados/config.json，填写 providers 和模型映射
java -jar target/glados-claw-2.4.2.jar agent "你好"
```

需要 Web 控制台、定时任务或插件渠道时，启动 `gateway`。默认控制台使用网关端口加 1，即 `http://127.0.0.1:10087`；实际端口以启动日志为准。

### 代码导航

| 关注点 | 包 |
| --- | --- |
| 入口与装配 | `cli`、`agent`、`bus` |
| 配置与运行环境 | `config`、`security`、`runtime` |
| 工具和外部能力 | `tools`、`mcp`、`plugin`、`skills` |
| 协同执行 | `collaboration`、`multiagent`、`harness` |
| HTTP 界面 | `web`、`channels` |
