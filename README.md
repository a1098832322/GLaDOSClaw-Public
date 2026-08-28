<div align="center">

# 💻 GLaDOS Claw

**超轻量个人 AI 助手框架** - 纯 Java 实现，支持多模型、多通道、插件扩展、多 Agent 协同与自我进化

> *别担心，你的 AI 不会放神经毒气，它只会帮你干活。*

[![Java](https://img.shields.io/badge/Java-17+-orange)](https://openjdk.org/)
[![Maven](https://img.shields.io/badge/Maven-3.x-blue)](https://maven.apache.org/)
[![Version](https://img.shields.io/badge/version-2.4.2-green)]()

部分代码和页面设计基于 [TinyClaw](https://github.com/Leavesfly/TinyClaw) 项目
![img.png](imgs/login.png)
![img.png](imgs/img.png)
![img.png](imgs/team.png)
</div>

### ✨ 核心特性

- **🤖 多模型支持** - 通过 OpenAI-compatible HTTP 接口访问多个 LLM Provider，Provider 和模型支持运行时重载。
- **💬 多入口接入** - CLI 一次性或交互式对话；Gateway 提供 Web 控制台、Webhook、消息总线、定时任务、心跳和渠道服务。
- **🛠️ 丰富工具集** - Agent 可读写工作空间、执行命令、搜索/抓取网页、管理会话、创建子 Agent、使用技能、调用 MCP 和插件。
- **🧠 智能记忆与进化** - 持久化会话、记忆、任务和 Token 用量，支持上下文压缩、反馈、反思和进化能力。
- **🤝 多 Agent 协同** - 创建持久化 Agent 和团队，使用服务端任务状态机、可靠 Outbox、消息预算、队列背压和运行审计协作，避免 Agent 空转对话。
- **🧭 Harness 智能选型** - 根据任务特征选择 `LOOP`、`GRAPH`、`MICROKERNEL` 或 `MULTI_AGENT`。
- **🔌 插件、技能与 MCP** - 兼容 OpenClaw 风格插件清单和 Node.js 桥接，技能使用 Markdown 定义。
- **📡 渠道扩展** - 内置钉钉（Stream/Webhook），并通过 `Channel` / `ChannelManager` 提供扩展接口。

---

### 📦 项目架构

```mermaid
flowchart LR
    U[用户] --> E{入口}
    E --> CLI[CLI agent]
    E --> WEB[Web Console API]
    E --> CH[渠道 / Webhook]
    CLI --> BUS[MessageBus]
    WEB --> BUS
    CH --> BUS
    BUS --> ROUTER[MessageRouter]
    ROUTER --> CTX[ContextBuilder]
    CTX --> STORE[Session / Memory]
    ROUTER --> REACT[ReActExecutor]
    REACT --> LLM[LLMProvider]
    REACT --> TOOLS[ToolRegistry]
    TOOLS --> EXT[MCP / Plugin / Skill / 临时协作]
    REACT --> BUS
    BUS --> OUT[CLI / Console / Channel 输出]
    WEB --> TEAM[TeamHandler]
    TEAM --> MAS[MultiAgentService]
    MAS --> BOARD[TaskBoard / Outbox / Audit]
    MAS --> QUEUE[AgentMessageQueue]
    TEAM --> HARNESS[HarnessService]
```

| 层 | 主要实现 | 职责 |
| --- | --- | --- |
| 入口层 | `GladosClaw`、`cli/*`、`WebConsoleServer`、`channels/*` | 命令、HTTP、Webhook 和渠道入口 |
| 消息层 | `MessageBus`、`MessageRouter` | 解耦入站消息、Agent 处理和出站消息 |
| Agent 层 | `AgentRuntime`、`ProviderManager`、`ContextBuilder`、`ReActExecutor` | 上下文、模型请求和工具循环 |
| 状态层 | `SessionManager`、`MemoryStore`、`CronStore`、`TokenUsageStore` | 会话、记忆、任务和统计持久化 |
| 扩展层 | `ToolRegistry`、`MCPManager`、`PluginManager`、`SkillsLoader` | 内置和外部能力注册 |
| 协作层 | `collaboration/*`、`MultiAgentService`、`AgentRegistry`、`TeamRegistry`、`TaskBoard` | 临时讨论/工作流，以及持久化团队、可靠投递、任务推进和运行治理 |
| 执行层 | `HarnessService`、四种 Harness、Selector | 任务架构选择和执行 |
| 管理层 | `WebConsoleServer`、`web/handler/*` | 配置、聊天、会话、文件和运行状态 |

#### 🤖 Agent 执行循环

```mermaid
sequenceDiagram
    participant User as 用户
    participant Router as MessageRouter
    participant Context as ContextBuilder
    participant LLM as LLM Provider
    participant Registry as ToolRegistry
    participant Store as Session/Memory
    User->>Router: 发送消息
    Router->>Context: 构建身份、技能、记忆和历史
    Context->>LLM: chat/completions 请求
    alt 模型返回工具调用
        LLM-->>Router: tool_calls
        Router->>Registry: 执行工具
        Registry-->>Router: 工具结果
        Router->>LLM: 继续 ReAct 迭代
    else 模型返回文本
        LLM-->>Router: 最终响应
    end
    Router->>Store: 保存消息和统计
    Router-->>User: 流式或非流式响应
```

#### 🧭 Harness 四种执行架构

| 类型 | 适用场景 |
| --- | --- |
| `LOOP` | 低复杂度、低风险的单 Agent 循环 |
| `GRAPH` | 步骤确定、需要 DAG、检查点和恢复的流程 |
| `MICROKERNEL` | 需要审批、资源预算或细粒度控制的任务 |
| `MULTI_AGENT` | 向指定持久化团队提交任务，由任务看板推导执行状态 |

默认 Selector 是规则型选择器。团队可使用 `FOLLOW_SYSTEM`，也可显式指定 Harness 架构；自动选型在配置启用且置信度达标时执行。自动选到 `MULTI_AGENT` 时保留在持久化团队路径，显式 `MULTI_AGENT` 则以 Harness 异步提交到指定团队。

### 🤝 持久化多 Agent 团队

项目同时提供调用期的 `collaborate` 协作和持久化的团队模式。前者适合一次性 `discuss`、`tasks`、`workflow`；后者适合有成员身份、队长、负责人、任务看板、恢复和审计要求的长任务。

```mermaid
flowchart LR
    USER[用户] --> LEADER[队长]
    LEADER -->|[@agentId: 任务]| TASK[TaskBoard + Outbox]
    TASK --> QUEUE[有界公平队列]
    QUEUE --> OWNER[任务负责人]
    OWNER -->|[TASK_COMPLETE:taskId]| VERIFY[服务端校验]
    VERIFY --> DONE[任务完成 / 结果回传 / 队长汇报]
```

团队协议和限制由服务端执行，而不是依赖提示词：

| 范围 | 当前规则 |
| --- | --- |
| 成员与任务边界 | `teamId` 强隔离；队长可委派，成员仅能完成自己进行中的任务；跨团队路由和无类型成员私聊被拒绝 |
| 任务协议 | 队长用 `[@agentId: 任务]` 创建任务；成员仅能发 `QUESTION/ANSWER taskId`；完成必须使用 `[TASK_COMPLETE:taskId]` |
| 可靠投递 | 任务与 `OutboxEvent` 同事务持久化；重启可重放，稳定消息 ID/去重键收敛重复投递；确定性拒绝会阻塞任务并保留原因 |
| 消息风暴防护 | 每根请求 60 条、每任务 20 条、私聊 30 条/分钟；连续超过 12 个无进展事件熔断；禁止自动私聊回传 |
| 队列背压 | 每 Agent 1000、全局 10000；80% 高水位拒绝低优先级消息；每次最多领取 4 条并按请求/任务公平轮转 |
| 生命周期 | `pause`/`cancel` 清理在途团队消息；恢复开启新 generation，只重投递 `PENDING`，原 `IN_PROGRESS` 转 `BLOCKED` 防止重复外部副作用 |
| 观测 | 团队详情、`/chat`、`/run` 的 `runtime` 返回任务/Outbox/队列/DLQ/最近失败与治理计数；看板保存最近 200 条任务审计 |

完整的消息格式、状态机、恢复语义、并发/RPM 覆盖和排障步骤见[Wiki：多智能体协同](wiki/11-多智能体协同.md)与[整体架构](wiki/02-整体架构.md)。

### 🗂️ 项目结构

```text
src/main/java/com/zl/ai/gladosclaw/
├── GladosClaw.java       # 主入口和 CLI 命令注册表
├── cli/                  # onboard、agent、gateway、status、cron、skills、mcp、demo
├── agent/ providers/     # AgentRuntime、ReAct、Provider 和流式解析
├── bus/ session/ memory/ # 消息总线、会话和记忆
├── tools/ skills/        # 工具注册、安全策略和技能系统
├── mcp/ plugin/          # MCP 客户端、插件和 Node.js 桥接
├── channels/             # 渠道抽象、钉钉和 Webhook
├── cron/ heartbeat/      # 定时任务和心跳
├── multiagent/           # 持久化团队、任务看板、Outbox、队列、运行与限流治理
├── collaboration/        # 调用期协同策略、讨论、任务和工作流执行
├── harness/              # 四种执行架构
├── evolution/ hooks/     # 反馈、反思、进化和钩子
├── security/             # 工作空间、命令和 SSRF 防护
└── web/                  # 控制台、认证和 REST Handler

src/main/resources/web/   # 控制台 HTML、CSS、JavaScript 和静态资源
src/main/resources/skills/# 随程序发布的技能
```

### 🚀 快速开始

### 环境要求

- Java 17+
- Maven 3.x
- 一个 OpenAI-compatible LLM API；本地 Ollama 可使用 `http://localhost:11434/v1`
- Node.js 仅在使用 Node.js 插件桥接时需要

### 构建、初始化和启动

```bash
git clone <repository-url>
cd GLaDOSClaw
mvn clean package
java -jar target/glados-claw-2.4.2.jar onboard
```

产物是带依赖的可执行 JAR：`target/glados-claw-2.4.2.jar`。没有配置时直接运行 JAR 也会自动进入 `onboard`。

```bash
java -jar target/glados-claw-2.4.2.jar agent
java -jar target/glados-claw-2.4.2.jar gateway
```

无参数启动时会在 Agent 和 Gateway 之间交互选择；也可使用 `-DlaunchMode=agent` 或 `-DlaunchMode=gateway`。Gateway 默认绑定 `127.0.0.1:10086`，启动日志会打印控制台和 Webhook 地址。

### Provider 和模型配置

配置文件默认是 `~/.glados/config.json`，工作空间默认是 `~/.glados/workspace`。Provider、模型和 Agent 参数也可在 Web Console 中维护。

```json
{
  "agent": {
    "workspace": "~/.glados/workspace",
    "model": "my-model",
    "maxTokens": 16384,
    "temperature": 0.7,
    "maxToolIterations": 20
  },
  "providers": {
    "openai": {
      "apiKey": "your-api-key",
      "apiBase": "https://api.openai.com/v1"
    }
  },
  "models": {
    "definitions": {
      "my-model": {
        "provider": "openai",
        "model": "gpt-4o-mini",
        "maxContextSize": 128000,
        "supportsVision": false
      }
    }
  }
}
```

内置 API Base 包括 OpenAI、OpenRouter、Anthropic、DeepSeek、智谱、Gemini、Groq、DashScope 和 Ollama，也支持自定义 OpenAI-compatible 地址。建议通过 `.env` 或环境变量保存密钥，常用变量有 `GLADOS_AGENT_WORKSPACE`、`GLADOS_AGENT_MODEL`、`GLADOS_AGENT_MAX_TOKENS`、`GLADOS_AGENT_TEMPERATURE`、`GLADOS_PROVIDERS_*_API_KEY` 和 `GLADOS_CHANNELS_*`。

### 📖 CLI 命令参考

| 命令 | 用途 |
| --- | --- |
| `onboard` | 创建/覆盖配置、工作空间目录和模板文件 |
| `agent` | 对话；支持 `-m/--message`、`-s/--session`、`--no-stream`、`-d/--debug` |
| `gateway` | 启动 Gateway、Web Console、Webhook、渠道、Cron 和 Heartbeat |
| `status` | 检查配置、工作空间、模型和 Provider 状态 |
| `cron` | 使用 `list/add/remove/enable/disable` 管理定时任务 |
| `skills` | 使用 `list/search/install/create/edit/remove` 管理技能 |
| `mcp` | 使用 `list/add/remove/test/tools` 管理 MCP 服务器 |
| `demo agent-basic` | 运行一轮固定问题的 Agent 演示 |
| `version`、`--version`、`-v` | 显示版本 |

```bash
java -jar target/glados-claw-2.4.2.jar agent -m "介绍当前工作空间中的项目"
java -jar target/glados-claw-2.4.2.jar agent -s my-session
java -jar target/glados-claw-2.4.2.jar status
java -jar target/glados-claw-2.4.2.jar cron list
java -jar target/glados-claw-2.4.2.jar skills list
java -jar target/glados-claw-2.4.2.jar mcp list
```

### 🛠️ 工具、技能、MCP 和插件

主要内置工具名为：`read_file`、`write_file`、`edit_file`、`list_dir`、`exec`、`web_search`、`web_fetch`、`message`、`cron`、`spawn`、`skills`、`plugin`、`collaborate`、`agent`、`team`、`task_board`、`rate_agent`、`vote_leader`、`social_network`、`query_token_usage`、`vision_analyze` 和 `harness`。部分协作工具只在 Gateway/团队上下文注册，MCP 和插件工具在连接/启用后动态注册。

技能通常位于 `~/.glados/workspace/skills/<skill-name>/SKILL.md`，可通过 `skills` 工具管理。环境配置中的“市场选择”支持 `custom` 和 `clawhub`：前者沿用自定义市场，后者从 ClawHub 获取并安装 Skill。MCP 支持 `sse`、`streamable-http` 和 `stdio`。插件使用 `openclaw.plugin.json`，可注册工具、Hook、Provider 或渠道；选择 `clawhub` 后插件页支持下载和安装 ClawHub 插件包，安装后需手动启用。手动启用/禁用状态持久化在工作区的 `plugins-state.json`，服务重启后会恢复。Node.js 插件需要 `package.json` 和 `dist/index.js`。插件页面标注为 BETA。

### 🖥️ Web Console 和数据目录

Gateway 控制台覆盖对话、通道、会话、Cron、工作空间、插件、技能、Skill 市场、MCP、Agent、团队、Provider、模型、环境、Token 用量、在线更新和反馈；支持流式对话、文件编辑、会话压缩和运行时配置更新。

```text
~/.glados/
├── config.json
└── workspace/
    ├── AGENTS.md / SOUL.md / USER.md / HEARTBEAT.md
    ├── memory/MEMORY.md、memory/topics/
    ├── sessions/              # 会话和工具调用记录
    ├── cron/jobs.json         # 定时任务
    ├── skills/、plugins/、plugins-state.json
    ├── multiagent/            # Agent、团队和消息队列
    └── token-usage/           # Token 统计
```

### 🔒 安全边界

- 默认只监听本机并启用 Web Console 会话认证；公网部署前必须修改密码并配置访问控制。
- 文件工具可由 `restrictToWorkspace` 限制在工作空间内；`exec` 受黑名单和超时保护，但不能视为无权限沙箱。
- 命中命令黑名单的高危命令（如 `sudo`、`shutdown`、`rm`）默认弹审批卡片，批准后仅本次放行；磁盘操作、内核模块、fork 炸弹等极危向量始终硬拦截（环境配置→安全配置→高危命令需要审批）。
- 外部 URL/MCP 请求受 SSRF 检查和超时约束；插件、技能和 MCP 启用前应审查源码、权限和凭据。

### 🧪 开发与测试

```bash
mvn test
mvn package
```

测试位于 `src/test/java/`，覆盖配置、消息总线、会话、工具注册、Hook、MCP、协作和 Harness。更多设计见 [`wiki/`](wiki/)，用户说明见 [`user_guide.md`](user_guide.md)。
