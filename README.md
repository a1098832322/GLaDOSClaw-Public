<div align="center">

# 💻 GLaDOS Claw

**超轻量个人 AI 助手框架** — 纯 Java 实现，支持多模型、多通道、插件扩展、多 Agent 协同与自我进化

> *别担心，你的 AI 不会放神经毒气——它只会帮你干活。*

[![Java](https://img.shields.io/badge/Java-17+-orange)](https://openjdk.org/)
[![Maven](https://img.shields.io/badge/Maven-3.x-blue)](https://maven.apache.org/)
[![Version](https://img.shields.io/badge/version-2.3.0-green)]()
---
基于[TinyClaw](https://github.com/Leavesfly/TinyClaw)项目构建

</div>
---

### ✨ 核心特性

- **🤖 多模型支持** — OpenAI 兼容接口，千问、DeepSeek 等一键切换
- **💬 多通道接入** — 钉钉机器人、Web 控制台、Webhook，可扩展
- **🔌 插件系统（BETA）** — 兼容 OpenClaw 插件生态，Node.js 桥接，热加载
- **🤝 多 Agent 协同** — 7 种模式（辩论/团队/角色扮演/共识/层级/工作流/动态路由）+ 工作流引擎
- **🧭 Harness 智能选型（2.3.0+）** — 四种执行架构（循环/图/微内核/多智能体）+ 选型器，团队任务入口自动/手动选型路由，微内核审批 + 资源预算
- **🧬 自我进化** — Prompt 自动优化 + 记忆进化 + 用户画像学习 + Agent 灵魂成长
- **🔌 MCP 协议** — 完整客户端实现，支持 SSE / Stdio / Streamable HTTP 三种传输
- **🛠️ 丰富工具集** — 文件操作、Shell 执行、网络搜索、定时任务、子代理等 15 个内置工具
- **🧩 技能系统** — Markdown 定义技能，语义搜索匹配，Skill 市场一键安装
- **⏰ 定时任务** — Cron 表达式、固定间隔，可视化管理
- **🧠 智能记忆** — 长期记忆存储，主题分类，自动整合去重，衰减归档
- **💓 心跳服务** — 周期性自主思考，保持 Agent 活跃度
- **🔒 安全沙箱** — 工作空间隔离 + 命令黑名单开关 + 路径防护
- **🖥️ Web 控制台** — 16 个功能页面，实时对话、会话管理、模型/插件/技能配置、定时任务

---

### 📦 项目架构

```
src/main/java/com/zl/ai/gladosclaw/
├── GladosClaw.java                    # 应用入口
├── agent/                           # Agent 核心引擎
│   ├── AgentRuntime.java            #   运行时：工具注册、模型管理、消息循环
│   ├── AgentLoop.java               #   生命周期管理与消息消费
│   ├── ReActExecutor.java           #   LLM 调用与工具迭代（ReAct 循环）
│   ├── ContextBuilder.java          #   分段式上下文构建
│   ├── SessionSummarizer.java       #   会话摘要与上下文压缩
│   ├── context/                     #   上下文模块（Identity/Bootstrap/Tools/Skills/Memory）
│   ├── evolution/                   #   自我进化（PromptOptimizer/FeedbackManager/MemoryEvolver）
│   └── collaboration/               #   多 Agent 协同编排（7 种模式 + 工作流引擎）
├── bus/                             # 消息总线（发布/订阅）
├── channels/                        # 消息通道（钉钉机器人等）
├── cli/                             # CLI 命令（agent / gateway / onboard / status 等）
├── config/                          # 配置模型与加载（Config / AgentConfig / ModelsConfig 等）
├── cron/                            # 定时任务引擎
├── heartbeat/                       # 心跳服务
├── logger/                          # 结构化日志
├── mcp/                             # MCP 协议客户端（SSE / Stdio / Streamable HTTP）
├── plugin/                          # 插件系统（Manifest / Loader / Manager / Bridge / Protocol）
├── providers/                       # LLM 调用（HTTPProvider + SSE 流式）
├── security/                        # 安全沙箱（SecurityGuard）
├── session/                         # 会话管理与持久化
├── skills/                          # 技能系统（加载/注册/搜索/安装）
├── tools/                           # Agent 工具集（15 个内置工具 + MCP 桥接 + Plugin 桥接）
├── util/                            # 工具类
├── voice/                           # 语音转写
└── web/                             # Web 控制台
    ├── handler/                     #   20+ REST API Handler
    ├── middleware/                   #   认证与 CORS 中间件
    └── GatewayBootstrap.java        #   网关启动器
```

---

### 🚀 快速开始

#### 环境要求

- Java 17+
- Maven 3.x
- LLM API Key
- Node.js ≥ 22（可选，仅插件功能需要）

#### 1. 构建

```bash
git clone <仓库地址>
cd GLaDOSClaw
mvn clean package -DskipTests
```

产物：`target/glados-claw-2.0.5.jar`

#### 2. 首次运行（自动初始化配置）

```bash
java -jar target/glados-claw-2.0.5.jar
```

选择 `2`（Gateway 模式）。首次启动自动生成配置文件和工作空间。

#### 3. 配置 API Key

方法一：编辑 `~/.glados/config.json`：

```json
{
  "providers": {
    "deepseek": {
      "apiKey": "your-api-key",
      "apiBase": "https://api.example.com/v1"
    }
  },
  "models": {
    "definitions": {
      "my-model": {
        "provider": "deepseek",
        "model": "actual-model-name"
      }
    }
  }
}
```

方法二：在 Web 控制台 → 提供商配置 → 模型管理中图形化配置。

#### 4. 访问 Web 控制台

打开浏览器访问 `http://127.0.0.1:10086`，默认用户名 `admin`，密码 `glados`。

#### 5. 与 AI 对话

在对话页面输入消息即可开始。AI 会自动调用工具完成任务。

---

### 📖 命令参考

| 命令 | 说明 |
|------|------|
| `java -jar glados-claw-2.0.5.jar` | 交互式启动（选择模式） |
| `java -jar glados-claw-2.0.5.jar agent` | Agent 交互模式 |
| `java -jar glados-claw-2.0.5.jar gateway` | 网关模式（Web + 通道） |
| `java -jar glados-claw-2.0.5.jar onboard` | 初始化配置 |
| `java -jar glados-claw-2.0.5.jar status` | 查看状态 |
| `java -jar glados-claw-2.0.5.jar demo agent-basic` | 运行演示 |

---

### 🛠️ 内置工具

| 工具 | 注册名 | 功能 |
|------|--------|------|
| `ReadFileTool` | `read_file` | 读取文件 ✓ 工作空间限制 |
| `WriteFileTool` | `write_file` | 写入文件 ✓ 工作空间限制 |
| `ListDirTool` | `list_dir` | 列出目录 ✓ 工作空间限制 |
| `EditFileTool` | `edit_file` | Diff 精确编辑 ✓ 工作空间限制 |
| `ExecTool` | `exec` | Shell 命令 ✓ 命令黑名单 |
| `WebSearchTool` | `web_search` | 网络搜索（Brave API） |
| `WebFetchTool` | `web_fetch` | 网页抓取 |
| `MessageTool` | `message` | 发送消息到通道 |
| `CronTool` | `cron` | 定时任务管理 |
| `SpawnTool` | `spawn` | 创建子代理 |
| `SkillsTool` | `skills` | 技能管理（list/install/create/edit/remove） |
| `PluginTool` | `plugin` | 插件管理（list/enable/disable） |
| `CollaborateTool` | `collaborate` | 多 Agent 协同 |
| `TokenUsageTool` | `token_usage` | Token 统计 |
| `SocialNetworkTool` | `social_network` | Agent 社交网络 |

MCP 服务器工具、插件工具自动注册。

---

### 🔌 插件系统（BETA）

兼容 OpenClaw 插件生态，通过 Node.js 桥接运行。

**安装插件：**

1. 将插件放入 `~/.glados/workspace/plugins/<plugin-name>/`
2. 在插件目录运行 `npm install`
3. Web 控制台 → 插件管理 → 扫描插件 → 启用

**支持的插件模式：**
- `register()` API（标准 OpenClaw 扩展）
- `defineToolPlugin`（ClawHub 工具插件）
- 静态 `toolList` 导出

**管理 API：** 插件工具注册后，AI 可通过 `plugin list` / `plugin enable` / `plugin disable` 自主管理。

---

### 🔒 安全防护

- **工作空间沙箱**：文件操作限制在 workspace 内
- **命令黑名单（可开关）**：阻止 `rm -rf`、`sudo`、`shutdown` 等危险命令
- **路径防护**：防止路径遍历攻击
- **通道白名单**：`allowFrom` 控制授权用户
- **Web 认证**：登录 Token + CORS 中间件

---

### 🖥️ Web 控制台

**16 个功能页面：**

| 菜单 | 页面 | 功能 |
|------|------|------|
| 💬 对话 | chat | 实时对话、流式输出、文件上传、会话管理 |
| 📶 通道 | channels | 消息平台接入（钉钉） |
| 👤 会话 | sessions | 对话历史浏览、搜索、删除 |
| ⏰ 定时任务 | cron | Cron 任务管理 |
| 📁 工作空间 | workspace | 文件浏览与在线编辑 |
| 🔌 插件 | plugins | 插件扫描、启用、管理 |
| 🧩 技能 | skills | 技能列表与编辑 |
| 🛍️ Skill 市场 | skill-marketplace | 社区技能安装 |
| 🖥️ MCP | mcp | MCP 服务器管理 |
| 🤝 协同 | collaboration | 多 Agent 协同记录 |
| 🔑 提供商 | models | API 提供商配置 |
| 📋 模型管理 | model-management | 模型定义管理（分页/筛选/搜索） |
| 🌍 环境配置 | environments | Agent 参数、功能开关、命令黑名单 |
| 📊 Token 用量 | token-usage | Token 消耗统计 |
| 🔄 在线更新 | update | 版本检查与在线升级 |

---

### 👥 团队管理架构（2.2.0+）

GLaDOSClaw 支持创建由多个 AI 智能体组成的持久化团队，在群聊中通过 `@` 机制进行点对点协作。支持任务看板、绩效追踪、团队记忆和多模型并发调度。

#### 核心概念

```
┌──────────────────────────────────────────────────────────────┐
│                      团队群聊                                 │
│                                                              │
│  👤 用户（我）  ──@队长──▶  🤖 队长（编排+委派+验收）         │
│      │                        │  @委派（私聊）                │
│      │                        ▼                              │
│      │              🤖 Agent B ──私聊──▶ 🤖 Agent C           │
│      │                                            │           │
│      ◀─────────── 群聊可见回复 ────────────────────┘          │
│                                                              │
│  📋 任务看板    📨 私聊通知    📊 绩效追踪    🧠 团队记忆      │
│  ⏰ 守护线程    ⏹️ 打断执行    🗜️ 压缩    👥 成员面板        │
└──────────────────────────────────────────────────────────────┘
```

| 角色 | 说明 |
|------|------|
| **用户（我）** | 团队中唯一的非 AI 成员，发起者、决策者和最终验收者 |
| **队长** | 接收用户任务，按依赖顺序编排委派，记录经验，验收成果 |
| **普通成员** | 被 @ 时响应，先检查前置产出再工作，完成后汇报 |
| **系统** | 私聊通知、成员进出、进度反馈、协同进度、任务自动推进 |

#### 通信模型：@ 点对点 + 私聊隔离

| 触发 | 行为 |
|------|------|
| 用户发消息不 @ | 只发给队长 |
| 用户 @某 agent | 只发给被 @ 的 agent |
| Agent @某 agent | **私聊**，群聊仅显示"📨 A 私聊了 B"，内容仅互相可见 |
| `@所有人` | 全员收到 |
| Agent 间互相 @ | 最多 5 轮，超出自动丢弃 |

#### 实时反馈

群聊中通过系统消息提供三层反馈让用户感知进度：

| 消息 | 时机 |
|------|------|
| 📨 已通知 {name} 处理此消息 | 消息投递完成 |
| 🤖 {name} 正在分析消息... | Agent 被唤醒，开始调用 LLM |
| 👥 团队协同已启动，预计 N 轮 | 协同讨论开始 |
| 🔄 协同进行中：第 N/M 轮 | 协同轮次进度 |
| ✅ 团队协同已完成 | 协同讨论结束 |
| ✅ 任务「X」已由 {name} 自动标记为完成 | 任务完成，自动推进链 |
| ⏰ 任务「X」可能已卡住 | 15 分钟无活动告警 |

#### 任务看板与自动推进

每个团队有独立的任务看板（`teams/{id}-tasks.json`），支持完整的状态流转：

```
⏳ 等待中 ──▶ 🔄 进行中 ──▶ ✅ 已完成（支持自动完成）
  │              │              │
  │              ├──▶ 🚫 已阻塞  │
  │              │       │      │
  │              │       └──▶ 🔄 继续执行
  │              │              │
  │              └──▶ ❌ 已取消  │
  │                             │
  └─────────────────────────────┘  ← 🔄 重新执行（针对已完成/已取消）
```

**自动完成**：Agent 回复中包含 "✅ 任务完成" 时 → 当前进行中的任务自动标记为已完成 → 下一个 PENDING 任务自动启动并通知对应 agent。

**任务看护**：守护线程每 5 分钟检查超过 15 分钟无活动的任务，发送群聊告警。

**操作**：看板中点击任务卡片 → 弹窗选择操作（执行/完成/阻塞/取消/重新执行），30 秒自动刷新。

**全量保留**：已完成/已取消任务**不截断**，全部保留在团队任务 JSON（`teams/{id}-tasks.json`）中；分组默认折叠避免界面膨胀。已完成/已取消任务不显示"X 分钟前"相对时间。

#### 多模型并发调度

```
scheduler（单线程轮询）→ workerPool（多线程并行）→ LLM 调用
                                                      │
                                         ┌────────────┴────────────┐
                                         │  Semaphore(provider:model) │
                                         │  同模型串行，异模型并行    │
                                         └─────────────────────────┘
```

同 provider+model 的 agent 自动排队，不同组合可并行执行，最大限度利用 API 配额。

#### 绩效追踪与奖惩

自动记录 agent 表现并施加硬措施：

| 连续问题数 | 手段 |
|-----------|------|
| 0 | 👍 正常迭代预算 |
| 2+ | 💡 迭代次数减半 |
| 3+ | ⚠️ 迭代减半 + prompt 警告 |

自动记录：SKIP 次数、迭代耗尽次数。任务完成时自动重置连续问题计数。

#### 队长汇报门禁（2.2.0+）

每轮任务全部完成时，**先强制队长向用户做总结汇报**，汇报完成后（或超时兜底）才进入评分结算，避免团队"干完活就沉默"：

| 时机 | 行为 |
|------|------|
| 本轮任务全部完成 | 群聊提示"📋 本轮任务已完成，队长将向用户总结汇报" |
| 队长收到 `[队长汇报]` 指令 | 必须立即在群聊中汇报：任务进度 / 结论产出 / 待办事项 |
| 队长已汇报 | 汇报后自动进入评分结算 |
| 队长 3 分钟未汇报 | 系统再次催办 |
| 队长 10 分钟未汇报 / 队长不可用 | 跳过汇报，自动进入评分结算（不卡死） |

> 队长在汇报中若又派新任务，则本轮未真正结束，等新任务完成后重新走汇报门禁。

#### 评分系统与队长选举（2.2.0+）

当团队所有任务完成（看板中无 PENDING/IN_PROGRESS/BLOCKED 任务）时，自动触发评分结算：

```
┌──────────────────────────────────────────────────────────────────────┐
│                        🎯 所有任务完成                               │
│                            │                                         │
│          ┌─────────────────┼─────────────────┐                       │
│          ▼                 ▼                 ▼                       │
│   ┌──────────────┐  ┌──────────────┐  ┌──────────────┐               │
│   │ 队长评分      │  │ Agent 互评   │  │ 用户评分      │               │
│   │ (rate_agent) │  │ (rate_agent) │  │ (页面滑块)    │               │
│   │ 给每位队员    │  │ 队友间打分   │  │ 团队+队长     │               │
│   └──────┬───────┘  └──────┬───────┘  └──────┬───────┘               │
│          │                 │                 │                       │
│          └─────────────────┼─────────────────┘                       │
│                            ▼                                         │
│                  ┌──────────────────┐                                │
│                  │  评分结算引擎     │  ← triggerScoreSettlement()     │
│                  │  最终分 =        │                                │
│                  │  绩效×0.30       │  自动采集：完成/跳过/迭代耗尽   │
│                  │ +互评×0.30       │  LLM 互评：rate_agent 工具      │
│                  │ +权威×0.40       │  队长评队员 / 用户评队长        │
│                  └────────┬─────────┘                                │
│                           │                                          │
│              ┌────────────┴────────────┐                             │
│              ▼                         ▼                             │
│      ┌──────────────┐          ┌──────────────┐                      │
│      │ 写入全局得分  │          │ 队长得分 < 6？ │                    │
│      │ AgentScore   │          │               │                    │
│      │ 持久化到磁盘  │          │  ┌─ 非队长 ≥ 2 │                    │
│      │ 更新平均分   │          │  │  → 选举     │                    │
│      └──────────────┘          │  └─ 非队长 < 2 │                    │
│                                │     → 自动提拔 │                    │
│                                └──────────────┘                      │
└──────────────────────────────────────────────────────────────────────┘
```

**评分公式**：

```
绩效分 = clamp(7.0 + 完成任务×0.3 - 惩罚跳过×0.3 - 迭代耗尽×0.5 - 连续问题×0.3, 0, 10)
        （注：前三跳不扣分，避免惩罚合理的 [SKIP]）

最终分 = round(绩效分×0.30 + 互评均分×0.30 + 权威评分×0.40, 2)

权威评分来源：
  普通成员 → 队长给的评分（取最新）
  队长    → 用户给的评分（取最新），若无则用队员均分，兜底 7.0

分数归一化：当 ≥3 人互评且全部集中在 5-9 分时，自动做 min-max 拉伸扩散到 0-10 全区间
```

**队长选举流程**：

```
┌─────────────────────────────────────────────────────────┐
│ 结算后队长得分 < 6                                        │
│     │                                                    │
│     ├─ 非队长成员 ≥ 2 人 ──→ 触发选举                     │
│     │   • 向所有非队长在线成员发 vote_leader 投票 prompt    │
│     │   • 收集投票（120 秒超时）                           │
│     │   • 前端展示票数排行 → 用户确认/否决                 │
│     │   • 确认 → 更换队长 → 群聊通知 👑                    │
│     │   • 否决 → 维持原队长 → 群聊通知 🗳️                  │
│     │                                                    │
│     └─ 非队长成员 < 2 人 ──→ 自动提拔为队长               │
└─────────────────────────────────────────────────────────┘
```

**新增工具**：

| 工具 | 用途 | 调用者 |
|------|------|--------|
| `rate_agent(target_id, score, comment)` | 给队友打分（0-10） | 队长 / Agent |
| `vote_leader(candidate_id)` | 队长选举投票 | 非队长 Agent |

**新增数据模型**：

| 模型 | 存储路径 | 内容 |
|------|----------|------|
| `AgentRating` | `teams/{id}-ratings.json` | 团队内所有评分记录 |
| `AgentScore` | `agent-scores.json` | 全局 Agent 得分（平均分 + 各队得分） |

**前端展示**：

- 群成员列表：每人右侧显示队内评分（🟢≥8 / 🟡6-7 / 🔴<6 三色）
- Agent 详情弹窗：平均得分 + 历史团队数 + 当前队内评分
- Agent 管理卡片：⭐ 平均分标签
- 任务完成时：用户评分弹窗（**星级点选** 团队分 + 队长分 + 建议文本框，5 星半星=0.5 步进，映射 0-10 分）
- 选举进行中：票数排行弹窗 + 确认/否决按钮

**评分奖惩联动**：

| 条件 | 效果 |
|------|------|
| 连续 2+ 问题 | 迭代预算减半 |
| 连续 3+ 问题 | 迭代减半 + prompt 警告 |
| 队长得分 < 6 | 触发不信任投票 / 自动更换 |
| 新 agent 默认分 | 10.0（后续根据实际表现调整） |
| 新成员入队 | 队内评分初始 = 全局平均分 |

**未参与本轮不计分**：完全未参与本轮讨论的成员（未发言、无任务、未打分、未被计入）**得分本轮保持不变**——实时更新和最终结算都跳过。只有产生过响应/任务/评分的成员才参与结算（`[SKIP]` 表态也算参与）。

#### 团队省Token模式（2.2.0+）

环境配置中提供开关（默认开启），通过重排 prompt 结构（静态前置+动态后置）利用 OpenAI 兼容 API 的前缀缓存机制，每条消息预估节省 30-40% input token。

| 维度 | 省Token模式 | 完全体模式 |
|------|------------|-----------|
| 群聊上下文 | 5 条 | 10 条 |
| 成员状态 | 统一「在线」 | 区分「忙碌/空闲」 |
| 任务看板 | 无相对时间 | 显示 N 分钟前 |
| 缓存前缀 | ~5000 tokens | ~150 tokens |
| 适用场景 | 高频协作、资费敏感 | 深度任务、精确状态感知 |

#### 三层记忆模型

```
┌──────────────────┐
│  会话摘要         │  SessionSummarizer：单 agent 对话压缩，复用环境配置参数
├──────────────────┤
│  团队记忆         │  TeamMemory：约定、教训、成员画像，所有成员共享并注入 prompt
├──────────────────┤
│  进化记忆         │  MemoryEvolver：跨团队提炼通用经验（待接线）
└──────────────────┘
```

#### 上下文压缩

自动：每次 agent 回复后检查 session，超出阈值自动异步压缩。手动：工具栏 🗜️ 按钮一键压缩全队。参数复用"环境配置"。

#### 打断与踢出

- ⏹️ 打断：成员面板中忙碌 agent 旁出现停止按钮，点击中止 LLM 调用
- 踢出团队自动中止：移除成员时自动调用 `abortAgent()`，同时终止其参与的协同

#### 工作空间

```
workspace/
├── agents/{id}/              # 智能体配置 + 个人产出
├── teams/{id}/               # 团队共享产出目录
├── teams/{id}.json           # 团队定义
├── teams/{id}-history.json   # 群聊历史持久化
├── teams/{id}-memory.json    # 团队共享记忆（约定/教训/画像/绩效）
├── teams/{id}-tasks.json     # 任务看板持久化
├── teams/{id}-ratings.json   # 团队评分记录
├── teams/{id}-private.json   # 团队私聊记录
└── agent-scores.json         # 全局 Agent 得分
```

#### 关键类结构

```
multiagent/
├── MultiAgentService.java     # 核心编排（消息/路由/记忆/任务/绩效/评分/选举/压缩/并发）
├── AgentRegistry.java         # 智能体注册中心（CRUD + JSON 持久化）
├── TeamRegistry.java          # 团队注册中心（CRUD + JSON 持久化）
├── AgentMessageQueue.java     # 消息队列（按 agent 隔离）
├── BracketTagParser.java      # [@agent: msg] 标签解析（兼容中文冒号、ID 空格）
├── TeamMemory.java            # 团队共享记忆（约定/教训/画像/绩效）
├── TaskBoard.java             # 任务看板（状态流转/自动推进/守护线程）
├── AgentDefinition.java       # 智能体定义模型
├── AgentRating.java           # 团队评分记录（评分条目 + 统计）
└── AgentScore.java            # 全局 Agent 得分（平均分 + 各队得分）

tools/
├── RateAgentTool.java         # Agent 互评工具（0-10 分 + 五档标准）
└── VoteLeaderTool.java        # 队长选举投票工具

web/handler/
├── AgentHandler.java          # REST API：CRUD/消息/打断/模型管理
└── TeamHandler.java           # REST API：团队CRUD/群聊/私聊/压缩/任务/成员变更
```

#### 群聊 UI

| 区域 | 内容 |
|------|------|
| 左侧列表 | 团队列表（名称、成员数、待处理 badge），悬停显示 ✏️编辑/🗑️解散 |
| 中间消息区 | 用户气泡（💬 右）、Agent 气泡（🤖 左）、系统消息（居中灰） |
| 顶部工具栏 | 团队名、状态、👥成员面板、📋任务看板、🗜️压缩、📁团队产出、⭐评分 |
| 📁 团队产出 | **浏览器版资源管理器**：Windows 风格图标网格、双击打开、右键菜单（预览/编辑/重命名/删除）、MD 富文本预览与文本编辑、86% 大弹窗（仅点 X 关闭）、保留"在系统资源管理器中打开"入口 |
| 底部输入 | @ 补全（含 @所有人 + 团队成员 ID），Enter 弹窗时选中不发送 |
| 右侧成员面板 | 状态圆点（🟡忙碌/⚫空闲）、👑队长、排队角标、⏹️打断，点击查详情+私聊 |
| 右侧任务看板 | 分组折叠（进行中/等待中/已阻塞/已完成/已取消），30s 自动刷新，点击卡片操作 |

---

### 🤖 Harness 框架自主选型（2.3.0+）

Harness 是 AI 运行时（Agent）的**外部控制系统**，统一了"任务如何被分解和执行"的抽象。GLaDOS 内置**四种架构** + **智能选型器（Selector）**，团队模式的任务入口可经 Selector 动态选型路由到对应架构执行。

#### 统一接口

```java
public interface Harness {
    HarnessResult execute(HarnessContext context) throws HarnessException;
    void abort();                                  // 优雅停止
    HarnessStatus getStatus();                     // IDLE/RUNNING/WAITING_APPROVAL/COMPLETED/FAILED/ABORTED/BLOCKED
    ArchitectureType getType();                    // LOOP/GRAPH/MICROKERNEL/MULTI_AGENT
}
```

#### 四种架构

| 架构 | 核心机制 | 适用场景 |
|------|----------|----------|
| **LOOP 循环驱动** | 单 Agent 在 while 循环中调用 LLM 并执行工具，直到满足停止条件 | 快速原型、简单问答、单工具调用 |
| **GRAPH 图执行** | 任务拆解为 DAG 节点按依赖执行，支持重试/条件分支/并行/自反思 | 流程固定的生产任务（如代码生成流水线） |
| **MICROKERNEL 微内核** | 轻量控制平面（调度器）+ Worker 池 + 审批网关 + 资源预算（token/时间） | 生产环境、对成本与风险严格管控的任务 |
| **MULTI_AGENT 多智能体** | Supervisor 拆解任务，委托专业 Agent 协作（并行/辩论），最后合并结果 | 复杂长期项目、需多技能协作 |

**实现策略（求同存异）**：LOOP/GRAPH/MULTI_AGENT 复用现有成熟实现（`ReActExecutor` / `WorkflowEngine` / 团队群聊），MICROKERNEL 为全新实现。

#### 智能选型器（Selector）

- **输入**：`TaskProfile`（复杂度/风险/反馈质量 1-5、token 预算、是否需人工审批、并行机会、确定性要求）或**自然语言**（由 LLM 解析，不可用时启发式 fallback）。
- **打分**：每架构按权重计算适配度得分 `fit = Σwᵢ·fᵢ`（权重可在配置中覆盖）。
- **硬规则**（覆盖打分）：需审批且高复杂→微内核；低复杂低风险→循环；确定性高→图。
- **输出**：`ArchitectureRecommendation`（架构 + 置信度 0-1 + 原因 + 推荐参数）。

**默认决策矩阵**：

| 任务特征 | 推荐架构 |
|----------|----------|
| 高确定性（固定流程） | GRAPH |
| 低确定性 + 低风险 + 高反馈 | LOOP |
| 低确定性 + 高风险 | MICROKERNEL（审批） |
| 低确定性 + 低反馈 | MULTI_AGENT（用人类/Agent 评估补足反馈） |
| 需人工审批（如删除生产数据） | MICROKERNEL（强制审批） |

#### 团队集成（入口选型 + 路由）

**每轮任务动态选型**——Selector 在每个任务入口实时运行，不绑定团队创建；同一团队不同轮次可走不同架构。也可在配置中指定 `defaultArchitecture` 固定。

| 入口 | 说明 |
|------|------|
| **`harness` 工具**（HarnessTool） | 队长/成员可调 `harness(task, action=select/run, architecture?, teamId?)`，对子任务选型并执行，结果回写群聊 |
| **`/api/harness`** | `select` / `execute` / `status/{id}` / `abort/{id}` / `approve/{execId}/{approvalId}` / `architectures` |
| **自动路由**（可选） | `harness.autoRouteEnabled=true` 时，团队广播入口先经 Selector；非多智能体且置信度达标 → 对应 harness 执行并回写群聊；否则走现有团队流程（默认关闭） |

- MULTI_AGENT 推荐恒回退到现有团队群聊流程（队长拆解、看板、评分等全部保留）。
- 微内核的高风险任务在 `WAITING_APPROVAL` 状态挂起，等待人工通过 `/api/harness/approve` 或回调批准后继续。

#### harness.log

Harness 关键事件（启动/迭代/节点完成/错误/终止/审批/token）输出到 `~/.glados/logs/harness.log`（按天滚动，保留 14 天）。

#### 配置（环境配置 → Harness 设置）

| 字段 | 默认 | 说明 |
|------|------|------|
| `enabled` | true | 是否启用 Harness 模块 |
| `autoRouteEnabled` | false | 团队任务入口自动选型路由 |
| `autoRouteConfidenceThreshold` | 0.6 | 自动路由最低置信度 |
| `defaultArchitecture` | 空 | 固定架构（不填则每轮动态选型） |
| `workerPoolSize` | 4 | 微内核 Worker 池大小 |
| `budgetTokens` | 0 | 微内核 token 预算（0=不限） |
| `selectorWeights` | 默认公式 | 选型器各架构权重覆盖 |

#### 代码结构

```
harness/
├── Harness.java  HarnessContext.java  HarnessResult.java  HarnessStatus.java
├── ArchitectureType.java  HarnessConfig.java  HarnessException.java
├── HarnessComponents.java  HarnessFactory.java  HarnessService.java  HarnessExecution.java
├── loop/     LoopBasedHarness.java
├── graph/    GraphBasedHarness.java  CheckpointStore.java
├── microkernel/  MicrokernelHarness.java  Planner.java  WorkerPool  ApprovalGateway.java
│                ResourceBudget.java  MicroTask.java
├── multi/    MultiAgentHarness.java
└── select/   HarnessSelector.java  RuleBasedHarnessSelector.java  LLMAwareHarnessSelector.java
              TaskProfile.java  ArchitectureRecommendation.java  SelectorConfig.java
tools/HarnessTool.java          # Agent 可调用的选型/执行工具
web/handler/HarnessHandler.java # /api/harness REST
```

---

### 🗂️ 工作空间结构

```
~/.glados/
├── config.json                  # 主配置文件
├── workspace/
│   ├── AGENTS.md                # Agent 行为指令
│   ├── SOUL.md                  # Agent 灵魂（自动进化）
│   ├── USER.md                  # 用户画像（自动学习）
│   ├── PROFILE.md               # 用户档案（自动更新）
│   ├── IDENTITY.md              # Agent 身份
│   ├── memory/                  # 长期记忆
│   │   ├── MEMORY.md            #   记忆索引
│   │   └── topics/              #   主题记忆
│   ├── sessions/                # 会话持久化
│   ├── skills/                  # 用户技能
│   ├── plugins/                 # 插件目录
│   ├── cron/                    # 定时任务
│   ├── agents/                  # 智能体定义与个人产出
│   │   ├── agent-xxx.json       #   智能体配置
│   │   └── agent-xxx/           #   智能体工作空间
│   ├── teams/                   # 团队管理
│   │   ├── team-xxx.json        #   团队定义
│   │   ├── team-xxx-history.json #  群聊历史
│   │   ├── team-xxx-memory.json  #  团队共享记忆
│   │   └── team-xxx/            #   团队共享产出目录
│   └── evolution/               # 进化数据
│       ├── prompts/             #   Prompt 变体
│       └── reflection/          #   工具修复记录
```

---

### 🧪 技术栈

| 组件 | 技术 |
|------|------|
| 语言 | Java 17 |
| 构建 | Maven |
| HTTP | OkHttp 4.12 |
| JSON | Jackson 2.17 |
| 日志 | SLF4J + Logback |
| CLI | JLine 3.25 |
| Cron | cron-utils 9.2 |
| 测试 | JUnit 5 + Mockito |
| 前端 | 原生 HTML/CSS/JS（零依赖） |

---

### 📚 文档

- [Gateway 模式用户手册](docs/gateway模式用户使用手册.md)

---

### 📄 License

[MIT License](https://opensource.org/licenses/MIT)
