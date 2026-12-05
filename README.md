<div align="center">

# 💻 GLaDOS Claw

**桌面 AI 助手与 Agent 平台** - Electron 桌面应用搭配 Java 后端，支持多模型、工具、知识库和多 Agent 协作

> *别担心，你的 AI 不会放神经毒气，它只会帮你干活。*

[![Java](https://img.shields.io/badge/Java-17+-orange)](https://openjdk.org/)
[![Maven](https://img.shields.io/badge/Maven-3.9.x-blue)](https://maven.apache.org/)
[![Version](https://img.shields.io/badge/version-3.0.2-green)]()

![桌面主对话](docs/guide-images/desktop-chat-current.png)
</div>

3.0.x 以 **Desktop** 为主要使用入口：在应用内配置模型、对话和工作空间，管理技能、插件、MCP、专家与知识库。独立 Gateway、Web 控制台和 CLI 仍可使用。徽标表示 3.0.2 版本线，当前源码完整版本为 `3.0.2-beta.8`，以版本文件为准。上图及下方截图使用隔离的演示数据，不连接真实模型或账号，界面随版本和操作系统可能有所不同。

[桌面用户手册](user_guide.md) · [桌面开发与更新说明](desktop/README.md) · [架构与开发文档](wiki/)

### ✨ 核心特性

- **🖥️ 桌面工作台** - 对话、工作空间、能力、专家团、知识库和设置集中在一个应用内；支持会话分组、搜索、导出与活动面板。
- **🤖 多模型支持** - 管理提供商、对话模型及思考能力，配置备选模型路由；生图、生视频能力取决于模型与适配协议。
- **🐾 桌宠** - 桌面角色与绑定会话互通，可显示任务状态、回复气泡和审批；支持更换兼容的皮肤及动作包。
- **💬 多入口接入** - 除桌面应用外，CLI 和独立 Gateway 也提供对话、Web 控制台、Webhook 与渠道服务。
- **🛠️ 丰富工具集** - Agent 可读写工作空间、执行命令、搜索/抓取网页、管理会话、创建子 Agent、使用技能、调用 MCP 和插件。
- **📚 本地知识库（RAG）** - 配置外部向量库与向量化服务，导入 Markdown、文本或文件夹，检索文档并检查索引一致性。
- **🎨 图片与视频** - 对话中可切换生图和视频模式、配置对应模型与适配包；参考附件及费用确认以模型能力和实际配置为准。
- **🌐 可插拔网络工具** - 搜索与网页抓取可分别配置，支持代理和自定义服务。
- **🔐 配置加密分享** - 将所选配置导出为 `.gladoss` 加密文件，在应用内预览并导入。
- **🧠 智能记忆与进化** - 持久化会话、记忆、任务和 Token 用量，支持上下文压缩、反馈、反思和进化能力。
- **🤝 多 Agent 协同** - 创建持久化 Agent 和团队，使用服务端任务状态机、可靠 Outbox、消息预算、队列背压和运行审计协作，避免 Agent 空转对话。
- **🧭 Harness 智能选型** - 根据任务特征选择 `LOOP`、`GRAPH`、`MICROKERNEL` 或 `MULTI_AGENT`。
- **🔌 插件、技能与 MCP** - 兼容 OpenClaw 风格插件清单和 Node.js 桥接，技能使用 Markdown 定义。
- **📡 渠道扩展** - 支持渠道服务和插件扩展；已接入的渠道会话可在桌面端查看和回复。

### 界面预览

| 模型与提供商 | 桌宠设置 |
| --- | --- |
| ![桌面模型设置](docs/guide-images/desktop-model-current.png) | ![桌宠设置](docs/guide-images/desktop-pet-settings.png) |

桌面使用流程及更多截图见[用户手册](user_guide.md)。

---

### 📦 项目架构

```mermaid
flowchart LR
    U[用户] --> E{入口}
    E --> DESKTOP[Electron Desktop]
    E --> CLI[CLI agent]
    E --> WEB[Web Console API]
    E --> CH[渠道 / Webhook]
    DESKTOP --> WEB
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
| 入口层 | `desktop/main`、`desktop/renderer`、`GladosClaw`、`WebConsoleServer`、`channels/*` | 桌面壳与界面、CLI、HTTP、Webhook 和渠道入口 |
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
    LEADER -->|"[@agentId: 任务]"| TASK[TaskBoard + Outbox]
    TASK --> QUEUE[有界公平队列]
    QUEUE --> OWNER[任务负责人]
    OWNER -->|"[TASK_COMPLETE:taskId]"| VERIFY[服务端校验]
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
desktop/                  # Electron 主进程、桌面界面、桌宠、打包及测试
src/main/java/com/zl/ai/gladosclaw/
├── GladosClaw.java       # 主入口和 CLI 命令注册表
├── cli/                  # onboard、agent、gateway、status、cron、skills、mcp、demo
├── agent/ providers/     # AgentRuntime、ReAct、Provider 和流式解析
├── bus/ session/ memory/ # 消息总线、会话和记忆
├── tools/ skills/        # 工具注册、安全策略和技能系统
├── mcp/ plugin/          # MCP 客户端、插件和 Node.js 桥接
├── channels/             # 渠道抽象、钉钉和 Webhook
├── cron/ heartbeat/      # 定时任务和 AI 主动检查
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

### 使用桌面应用

使用适合操作系统和架构的桌面发行包安装并启动 GLaDOS。首次启动按界面创建本机账号并配置模型；已有配置可登录后继续使用。发行包将桌面壳、界面、Java 后端和对应运行时作为整体交付。模型服务及知识库所需的外部服务需要另行配置。

在“设置 → 关于与帮助 → 关于 → 版本与更新”检查桌面应用更新。安装包是否可获得、签名及自动更新支持取决于具体发行产物；不要将独立 Gateway 的更新地址当作桌面更新目录。详细操作见[桌面用户手册](user_guide.md)。

### 从源码运行 Desktop

- Java 17、Maven 3.x 和 Node.js/npm；模型调用需要可用的模型服务及凭据。
- 在仓库根目录执行以下命令。开发模式使用本机 Java 和 `target/` 中的后端 JAR；若目录中有多个旧版本，启动前请核对所选 JAR，避免误用。

```bash
git clone <repository-url>
cd GLaDOSClaw
npm install
npm install --prefix desktop
npm run check:version --prefix desktop
mvn -DskipTests package
npm run check:version --prefix desktop -- --jar
npm start --prefix desktop
```

当前源码版本以 `pom.xml` 和 `desktop/package.json` 为准，后端产物为 `target/glados-claw-<版本>.jar`。`mvn package` 同时构建内嵌 Web 资源，因此根目录的 npm 依赖也是必需的。桌面开发启动不会生成安装包；发行打包及版本校验见[桌面开发说明](desktop/README.md)。

### 独立 Gateway 和 CLI

```bash
# 将 <版本> 替换为 pom.xml 中的完整版本，例如 3.0.2-beta.8
java -jar target/glados-claw-3.0.2-beta.8.jar onboard
java -jar target/glados-claw-3.0.2-beta.8.jar agent
java -jar target/glados-claw-3.0.2-beta.8.jar gateway
```

没有配置时也可通过 `onboard` 初始化。Gateway 默认绑定 `127.0.0.1:10086`，启动日志会打印控制台和 Webhook 地址。版本变化时请相应调整 JAR 路径。

### Provider 和模型配置

配置文件默认是 `~/.glados/config.json`，工作空间默认是 `~/.glados/workspace`。Provider、模型和 Agent 参数可在 Desktop 设置或独立 Web Console 中维护。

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
        "supportsVision": false,
        "supportsThinking": false,
        "thinkingProtocol": "none",
        "thinkingLevels": [],
        "thinkingDefaultLevel": "medium",
        "maxConcurrency": 0,
        "rpmLimit": 0
      }
    }
  }
}
```

思考模型（如 DeepSeek R1、Qwen3-thinking、OpenAI o1）需在模型定义里设置 `supportsThinking: true` 并指定 `thinkingProtocol`（`reasoning_effort`、`enable_thinking`、`thinking_object` 之一）；`thinkingLevels` 为空时使用协议默认档位，`thinkingDefaultLevel` 指定未匹配请求档位时的回退。Agent 层通过 `agent.thinkingEnabled` 开启思考输出、`agent.thinkingLevel` 设置主对话档位，可用 `subagentThinkingEnabled`/`subagentThinkingLevel` 独立覆盖子 Agent。

内置 API Base 包括 OpenAI、OpenRouter、Anthropic、DeepSeek、智谱、Gemini、Groq、DashScope、Ollama，也支持自定义 OpenAI-compatible 地址。建议通过 `.env` 或环境变量保存密钥，常用变量有 `GLADOS_AGENT_WORKSPACE`、`GLADOS_AGENT_MODEL`、`GLADOS_AGENT_MAX_TOKENS`、`GLADOS_AGENT_TEMPERATURE`、`GLADOS_PROVIDERS_*_API_KEY` 和 `GLADOS_CHANNELS_*`。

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
| `share` | 配置加密分享：`export/inspect/import/decrypt` `.gladoss` 信封，离线可用 |
| `demo agent-basic` | 运行一轮固定问题的 Agent 演示 |
| `version`、`--version`、`-v` | 显示版本 |

```bash
java -jar target/glados-claw-3.0.2-beta.8.jar agent -m "介绍当前工作空间中的项目"
java -jar target/glados-claw-3.0.2-beta.8.jar agent -s my-session
java -jar target/glados-claw-3.0.2-beta.8.jar status
java -jar target/glados-claw-3.0.2-beta.8.jar cron list
java -jar target/glados-claw-3.0.2-beta.8.jar skills list
java -jar target/glados-claw-3.0.2-beta.8.jar mcp list
```

### 🛠️ 工具、技能、MCP 和插件

主要内置工具名为：`read_file`、`write_file`、`edit_file`、`list_dir`、`view_image`、`ask_user`、`exec`、`web_search`、`web_fetch`、`generate_image`、`generate_video`、`knowledge_base_search`、`knowledge_base_ingest`、`knowledge_base_delete_document`、`message`、`cron`、`spawn`、`skills`、`plugin`、`collaborate`、`agent`、`team`、`task_board`、`rate_agent`、`vote_leader`、`social_network`、`query_token_usage` 和 `harness`。其中 `view_image` 是唯一的看图入口（单张或整个目录，分批翻页）：主模型支持多模态时图片直接作为附件注入对话，否则自动降级为用识图模型转述；`ask_user` 让 Agent 拿不准时向用户发起结构化问询（一次最多 4 题，单选/多选），CLI 终端与控制台弹窗都会阻塞等待作答，团队模式下问询路由回本轮任务的发起人；`generate_image` / `generate_video` 在对话中直接点名模型生成图片/视频（配置相应模型后注册），`knowledge_base_*` 在知识库就绪时注册（replace/delete 强制人工确认）。部分协作工具只在 Gateway/团队上下文注册，MCP 和插件工具在连接/启用后动态注册。

技能通常位于 `~/.glados/workspace/skills/<skill-name>/SKILL.md`，可通过 `skills` 工具管理。环境配置中的“市场选择”支持 `custom` 和 `clawhub`：前者沿用自定义市场，后者从 ClawHub 获取并安装 Skill。MCP 支持 `sse`、`streamable-http` 和 `stdio`。插件使用 `openclaw.plugin.json`，可注册工具、Hook、Provider 或渠道；选择 `clawhub` 后插件页支持下载和安装 ClawHub 插件包，安装后需手动启用。手动启用/禁用状态持久化在工作区的 `plugins-state.json`，服务重启后会恢复。Node.js 插件需要 `package.json` 和 `dist/index.js`。插件页面标注为 BETA。

### 🖥️ Web Console 和数据目录

Gateway 控制台覆盖对话、通道、会话、Cron、工作空间、插件、技能、Skill 市场、MCP、Agent、团队、Provider、模型、环境、Token 用量、本地知识库、网络工具、安全审计、在线更新和反馈；支持流式对话、文件编辑、会话压缩和运行时配置更新。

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

- 默认只监听本机；Web Console 只有在配置了用户名和密码（或密码哈希）时才启用会话认证。公网部署前必须配置强凭据并收窄访问范围。
- 安全配置为四组：授权审批模式（手动/智能/自动/全自动）、文件与工作空间访问、命令审批规则、安全审计 AI（环境配置→安全配置）。主对话输入框上方会显示审计 AI 的当前状态。
- 文件与工作空间访问只决定可访问哪些目录；手动、智能和自动模式下，命中命令规则的命令会触发一次审批，全自动模式以风险确认替代逐项授权。规则不是黑名单、不会硬拒绝。
- 开启安全审计 AI 后，需要审批的命令与文件变更会由审计模型代审；AI 明确允许且审计记录先成功落盘才会自动放行。模型拒绝、超时、限流、无法安全脱敏或不可用时转人工；目录例外（工作空间外且未放开访问范围）只由人工决定。审计模型没有工具执行权限，也不能扩大可访问目录。
- `exec` 受命令规则、模式分类与超时保护，但不能视为用户可配置的无权限沙箱。`sandboxAvailable` 只是执行层能力字段；平台无法可靠约束命令路径效果时会明确提示，不会伪报"严格仅工作空间"。
- 安全审计记录支持按“审批方式”筛选 AI 审批（含转人工）或人工审批，其他候选筛选值由当前记录提供。
- 外部 URL/MCP 请求受 SSRF 检查和超时约束；插件、技能和 MCP 启用前应审查源码、权限和凭据。

### 🧪 开发与测试

```bash
npm install                 # 首次开发前安装前端构建依赖（esbuild）
npm install --prefix desktop
mvn test
mvn package
npm test --prefix desktop   # Electron 主进程及桌面模块单元测试
npm run test:desktop        # Desktop 界面浏览器回归
npm run test:browser        # 前端 JS 回归测试（Playwright，直接服务 src/main/resources/web，无需先打包）
node scripts/capture-desktop-guide.js  # 用隔离演示数据更新主要桌面截图
```

Java 测试位于 `src/test/java/`；桌面测试位于 `desktop/test/`，独立 Web 回归测试位于 `src/test/browser/`。更多设计见 [`wiki/`](wiki/)，用户说明见 [`user_guide.md`](user_guide.md)。

#### 测试的 home 沙箱（重要）

测试**绝不读写**你真实的 `~/.glados`。`HomeSandbox` + `IsolatedHomeExtension` 通过 JUnit 5 的 `Extension` 自动注册（`src/test/resources/META-INF/services/org.junit.jupiter.api.extension.Extension`），在所有测试类执行前把 `user.home` 指向 `target/test-home/` 下的临时目录，并复制一份真实 `~/.glados/config.json` 到沙箱内。

- 覆盖测试**不会**影响你真实的 `config.json`；测试内建用户等成功路径只写沙箱副本。
- 副本里的凭据字段（`apiKey`/`secret`/`token`/`password`/`credential`）会被递归置空，保证测试进程内不存在可用密钥，也不会误发真实付费请求。
- 需要读写配置的测试请用 `@TempDir` 或 `HomeSandbox.root()` 下的路径，不要触碰真实 home。
- 闸门：`node scripts/check-test-home-isolation.js` 会拦截无参 `ConfigLoader.load()`、写默认配置路径、以及 `System.getenv("HOME")` 这类绕过沙箱的写法；CI 的 unit job 会执行它。

```bash
node scripts/check-test-home-isolation.js   # 校验测试未读写真实 home 配置
```
