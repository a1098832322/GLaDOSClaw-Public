# GLaDOS Claw Web 控制台配置指南

> **适用版本**：GLaDOS Claw 2.6.1
> **适用场景**：通过浏览器访问 Web 控制台完成首次配置与日常管理
> **前置条件**：已完成 `onboard` 初始化，并通过 `gateway` 命令启动了服务

---

## 目录

1. [首次安装与 onboard 初始化](#1-首次安装与-onboard-初始化)
2. [配置文件与 config.json 说明](#2-配置文件与-configjson-说明)
3. [访问控制台](#3-访问控制台)
4. [登录与安全设置](#4-登录与安全设置)
5. [提供商配置（接入大模型）](#5-提供商配置接入大模型)
6. [模型管理](#6-模型管理)
7. [选择当前激活模型](#7-选择当前激活模型)
8. [环境配置（智能体参数）](#8-环境配置智能体参数)
9. [MCP 配置](#9-mcp-配置)
10. [插件与渠道配置](#10-插件与渠道配置)
11. [技能与 Skill 市场](#11-技能与-skill-市场)
12. [Agent 管理与团队](#12-agent-管理与团队)
13. [多 Agent 协同](#13-多-agent-协同)
14. [成员与权限（团队部署）](#14-成员与权限团队部署)
15. [定时任务](#15-定时任务)
16. [会话管理](#16-会话管理)
17. [Token 用量查看](#17-token-用量查看)
18. [记忆/梦境（Dreaming）](#18-记忆梦境dreaming)
19. [AI 进化审核](#19-ai-进化审核)
20. [工作空间](#20-工作空间)
21. [在线更新](#21-在线更新)
22. [问题反馈](#22-问题反馈)
23. [用户手册（内置指南）](#23-用户手册内置指南)
24. [常见问题](#24-常见问题)
25. [附录：config.json 全配置项对照表](#25-附录configjson-全配置项对照表)

---

## 1. 首次安装与 onboard 初始化

`onboard` 是 GLaDOS Claw 的初始化命令，负责创建**默认配置文件**和**工作空间目录结构**。首次安装后必须运行一次。

### 1.1 运行 onboard

```bash
java -jar glados-claw-2.6.1.jar onboard
```

### 1.2 交互过程（需要用户做什么）

运行后是**交互式**流程，全程按提示输入即可：

**第 1 步：确认是否覆盖已有配置（仅当配置已存在时出现）**

```
配置已存在于 ~/.glados/config.json
覆盖？
```

- 输入 `y` → 继续，覆盖重建默认配置
- 输入其他任意内容 → 中止（不会覆盖，安全退出）

> 💡 首次安装时 `~/.glados/config.json` 尚不存在，不会出现此提示，直接进入下一步。

**第 2 步：配置 Gateway 访问认证（关键交互）**

```
配置 Gateway 访问认证:
  - 用户名默认: admin
  - 密码至少 12 个字符，不提供默认值

请输入 Gateway 用户名 [如：admin]:
请输入 Gateway 密码（至少 12 个字符）:
```

| 输入项 | 规则 | 说明 |
| --- | --- | --- |
| 用户名 | 直接回车使用默认 `admin` | 也可自定义 |
| 密码 | **至少 12 个字符**，不满足会循环要求重输 | 无默认值，必须设置 |

密码输入成功后，会以掩码形式回显（如 `a***d`，只显示首尾字符）并提示"Gateway 认证配置完成"。

**第 3 步：完成**

```
🚀 glados 已就绪！

下一步：
  1. 将你的 API 密钥添加到 ~/.glados/config.json
  2. 聊天：java -jar glados.jar agent -m "Hello!"
```

> 📌 这里设置的**用户名/密码就是 Web 控制台（http://127.0.0.1:10087）的登录凭据**，请务必记住！

### 1.3 onboard 会创建什么

执行后自动生成：

**① 配置文件**

```
~/.glados/config.json    ← 全局配置（权限 600，仅当前用户可读写）
```

**② 工作空间目录结构**

```
~/.glados/workspace/
├── memory/            # 记忆系统
│   ├── MEMORY.md      # 记忆索引文件
│   ├── topics/        # 主题记忆文件
│   └── HEARTBEAT.md   # AI 主动检查上下文文件
├── skills/            # 技能目录
├── sessions/          # 会话历史
├── cron/              # 定时任务配置
├── AGENTS.md          # Agent 行为指令
├── SOUL.md            # Agent 个性定义
├── USER.md            # 用户信息模板
├── IDENTITY.md        # Agent 身份信息
└── PROFILE.md         # 配置信息
```

**③ 不创建任何 Provider / 模型**

`config.json` 里的 `providers` 与 `models.definitions` 都是空的，`agent.model` 也为空。历史版本会自动生成 `example-provider`、`dashscope` 两个样例提供商及其模型，现已移除——请在控制台「设置 → 模型」或桌面首次引导中自行添加。

### 1.4 重新初始化

- 再次运行 `onboard` 会提示"覆盖？"，输入 `y` 会**重置为默认配置**（会丢失手动修改的配置，建议先备份）
- 配置目录固定为 `~/.glados/`，删除该目录即回到全新状态

---

## 2. 配置文件与 config.json 说明

### 2.1 配置文件位置

所有配置集中存放在 **`~/.glados/config.json`**（Linux/macOS 的 `$HOME/.glados/config.json`，Windows 为 `%USERPROFILE%\.glados\config.json`）。

> 📌 文件权限为 `600`（仅当前用户可读写），含 API Key、密码等敏感信息，请勿共享该文件。

### 2.2 配置加载优先级

GLaDOS Claw 按以下顺序加载配置，**优先级从高到低**：

| 加载来源 | 说明 |
| --- | --- |
| 系统环境变量 | 🔺 最高（如 `GLADOS_UPDATE_URL`） |
| `.env` 文件 | ↑ 项目/运行目录下的环境文件 |
| `config.json` | ↓ 主配置文件 |
| 内置默认值 | 🔻 最低 |

> 📌 通过 Web 控制台修改的配置会写回 `~/.glados/config.json`。**环境变量优先级高于文件**，两者冲突时以环境变量为准。

### 2.3 config.json 顶层结构

config.json 采用分层 JSON，2.5.0 共 **13 个顶层模块**：

```json
{
  "models":        { ... },   // 模型定义（模型管理页）
  "agent":         { ... },   // Agent 参数（环境配置页）
  "channels":      { ... },   // 通道状态（通道页）
  "providers":     { ... },   // 提供商凭据（提供商配置页）
  "gateway":       { ... },   // Web 网关
  "tools":         { ... },   // 工具配置
  "socialNetwork": { ... },   // 社交网络
  "mcpServers":    { ... },   // MCP 服务器（MCP 页）
  "update":        { ... },   // 在线更新
  "marketplace":   { ... },   // Skill 市场
  "externalServices": { ... }, // 外部服务（反馈）
  "team":          { ... },   // 团队权限（成员与权限页）
  "dreaming":      { ... }    // 记忆梦境（Dreaming 页）
}
```

> 🆕 2.5.0 新增顶层模块：`team`（团队部署/角色权限）、`dreaming`（记忆梦境整理）。

每个模块的完整字段说明见 **[第 25 章：附录 config.json 全配置项对照表](#25-附录configjson-全配置项对照表)**。

---

## 3. 访问控制台

### 3.1 启动服务

```bash
java -jar target/glados-claw-2.6.1.jar gateway
```

### 3.2 打开浏览器

访问：**http://127.0.0.1:10087**

> 📌 网关默认端口为 `10086`，Web 控制台默认使用相邻端口 `10087`。**实际端口以启动日志为准**。

### 3.3 控制台页面总览

左侧边栏包含以下功能分组（2.5.0 建立，2.6.x 增补）：

| 分组 | 页面 |
| --- | --- |
| 💬 工作台 | 对话、会话记录、定时任务 |
| ⚡ AI 能力 | 专家团、团队协作、技能、技能市场、插件、外部工具（MCP）、本地知识库（🆕 2.6.1）、网络工具（🆕 2.6.x） |
| ⚙️ 配置管理 | 提供商、模型管理、通道、环境配置、成员与权限 |
| ◌ 运行维护 | Token 用量、安全审计记录、记忆与梦境、工作空间、在线更新 |
| 📚 帮助 | 用户手册、问题反馈 |

登录后的主界面（对话页）：

![对话页](guide-images/03-chat.png)

> 📌 左侧为全局导航与历史会话列表，右侧为对话交互区，底部为输入框（Enter 发送、Shift+Enter 换行）。右上角显示当前模型，底部状态栏显示 Token 消耗与上下文占比。

### 3.4 工作空间页面

**路径**：运行维护 → **工作空间**

工作空间页用于浏览和管理 Agent 的工作空间文件（`~/.glados/workspace/`）：

- 树形目录浏览，支持展开/折叠
- 显示文件大小与修改时间
- 支持查看核心文件（AGENTS.md、SOUL.md、USER.md、IDENTITY.md、PROFILE.md 等）
- 复制文件路径、新建/编辑/删除文件

页面效果：

![工作空间](guide-images/03a-workspace.png)

> 📌 工作空间是默认的文件与命令影响范围。`fileAccess=WORKSPACE_ONLY` 时，工作空间外路径可以申请单次例外；这不是可在安全配置页选择的系统沙箱。

### 3.5 用户手册（内置指南）

**路径**：帮助 → **用户手册**

GLaDOS Claw 内置了完整的用户指南，在 Web 控制台内即可查阅：

- 指南概览、快速开始、配置指南、CLI 命令
- 核心运行时：Agent 引擎、消息与渠道、LLM Provider、工具系统、MCP、会话与记忆
- 高级能力：多智能体协同、自我进化、Skills、定时与 AI 主动检查、安全与沙箱、Web 控制台、语音转写、Hooks
- 开发与支持：扩展开发、FAQ

页面效果：

![用户手册](guide-images/03b-guide.png)

> 📌 内置指南与项目 WIKI 内容同步，是排查问题时的首选参考资料。

---

## 4. 登录与安全设置

### 4.1 首次登录

- **用户名**：onboard 初始化时设置的（默认 `admin`）
- **密码**：onboard 初始化时你设置的密码（**注意：不是默认 glados！**）

登录页面：

![登录页](guide-images/04-login.png)

> ⚠️ 仅当从旧版本升级、且 config.json 里没有设置过密码时，才可能沿用默认密码 `glados`。**首次登录后请修改为强密码。**

### 4.2 修改密码

进入 **设置 → 环境配置 → 安全配置**，修改 `gateway.username` 和 `gateway.password`。

> 🔒 **安全提醒**：
> - 如果要把服务暴露到非本机网络，**必须先修改默认凭据**，再收窄 `corsOrigin`（跨域来源）
> - 不要使用无限制的 `corsOrigin: *`
> - 生产环境建议使用 `passwordHash`（密码哈希）而不是明文密码
> - 开启团队模式（成员与权限）后，团队成员按角色访问，需保证至少一个可用的 owner 账号

---

## 5. 提供商配置（接入大模型）

**路径**：配置管理 → **提供商**

### 5.1 添加提供商

点击 **「+ 添加提供商」**，填写：

| 字段 | 说明 |
| --- | --- |
| 提供商名称 | 自定义名称，用于标识（如 `deepseek`、`openai`） |
| 显示名称 | 界面展示名称（可选） |
| API Base | OpenAI 兼容接口地址（如 `https://api.deepseek.com/v1`） |
| API Key | 你的密钥 |

> 💡 也可从预设列表（`modalProviderPreset`）快速选择常见提供商。

### 5.2 修改提供商

在提供商卡片上点击编辑，可修改 API Base、API Key 等。API Key 保存后仅显示掩码（`***`），不会明文回显。

### 5.3 测试连接

部分提供商卡片提供连接测试功能，用于验证 API Key 与接口地址是否可用。

### 5.4 流式恢复（断连重连）

🆕 2.6.x：每个提供商可配置流式响应的恢复策略。默认值即可用，通常无需修改。

| 字段 | 默认值 | 范围 | 说明 |
| --- | ---: | ---: | --- |
| 恢复模式 | `safe` | disabled/safe/continuation | `safe` 只做"首输出前安全重试"；`continuation` 额外允许纯文本自动续写（需同时开启下一项）；`disabled` 完全不重试 |
| 最大重试次数 | 3 | 0~5 | 首次请求之外的重连次数 |
| 退避基准 | 500ms | 100~10000 | 指数退避的起点 |
| 退避上限 | 10000ms | 500~30000 | 单次等待上限（`Retry-After` 另有 60 秒硬上限） |
| 退避抖动 | 开 | 布尔 | 加入 ±10% 抖动，避免多会话同时重连 |
| 恢复总时限 | 60000ms | 1000~300000 | 一次请求内所有重试的总时间上限 |
| 传输方式 | `auto` | auto/http1/http2 | `auto` 下本地 HTTP/2 传输失败会尝试一次 HTTP/1.1 回退 |
| 流空闲超时 | 300000ms | 1000~3600000 | 流内长时间无数据视为中断 |
| 允许纯文本自动续写 | 关 | 布尔 | 断流后自动接着写。模型可能重复或改变结论，默认关闭 |
| 续写次数上限 | 1 | 0~2 | 自动续写的最大次数 |

安全边界（不随配置放宽）：

- **只有"首输出前"才自动重试**：一旦已经向用户输出文本或思考内容，默认不从头重放；已出现工具调用信号时**绝不**自动重放（避免重复执行命令、写文件或重复计费）。
- 任务/请求提交只发生一次；重试只针对可重试的瞬态错误（连接失败、读超时、408/429/5xx、SSE 未正常结束、`upstream_http2_stream_error` 等 Provider 瞬态错误）。401/403/400/404、上下文超限、内容策略拒绝、解析失败一律不重试。
- Provider 在 SSE 里返回的 `upstream_http2_stream_error` 属于 Provider 侧上游错误，不会触发本地 HTTP/1.1 回退（回退只处理本地传输层的 HTTP/2 失败）。
- 用户点击停止、会话关闭或 Provider 关闭会立即打断退避等待，不会继续重试。
- 日志只记录请求关联 ID、尝试次数、失败类别、传输方式、已输出长度与脱敏错误摘录；不记录提示词、完整响应或 API Key。

**流式中断后的"继续生成"**：如果流在已经输出部分内容后中断，页面会保留已生成内容并显示"流式响应中断"卡片，提供「继续生成」（接着写，服务端会做边界去重）与「重新开始」（重发原请求）两个入口。工具调用过程中中断时，卡片会给出更高优先级警告且禁用「继续生成」，需要先人工确认工具执行状态。

页面效果（深色主题，卡片网格展示已配置的服务商）：

![提供商配置](guide-images/05-providers.png)

> 📌 每张卡片显示服务商名称、授权状态（绿色"已授权"/红色"未授权"）、API Base 与脱敏后的 API Key，底部有"设置"（编辑）和"删除"按钮。

---

## 6. 模型管理

**路径**：配置管理 → **模型管理**

模型管理页维护"模型定义"——把某个**模型展示名**映射到 Provider、实际模型名和参数。

### 6.1 添加模型

点击 **「+ 添加模型」**，填写：

| 字段 | 说明 |
| --- | --- |
| 模型名称 | 展示名（如 `deepseek-v4-flash`），供 `agent.model` 引用 |
| 提供商 | 选择已配置的提供商 |
| 实际模型 | Provider 侧的真实模型 ID |
| 上下文长度 | 模型上下文窗口大小（Token），如 32768、65536 |
| 最大并发 | 同时请求数上限（可选） |
| RPM | 每分钟请求数上限（可选） |
| 描述 | 备注（可选） |
| 状态 | 启用/停用 |
| 思考 | 是否启用思考（reasoning）模式 |
| 多模态 | 是否支持图片输入（识图） |

### 6.2 筛选与编辑

- 顶部可按 **提供商** 筛选、按 **模型名称** 模糊搜索
- 每行可点击 **检测**，发送一次最小化的非流式请求，验证实际模型 ID、API 地址和响应解析是否正常
- 检测结果显示成功/失败、耗时、HTTP 状态和响应摘要；检测失败不会切换当前激活模型，也不会自动重试
- 每行可编辑/删除模型定义

> 📌 连通性检测默认不携带思考参数，只回答“普通模型请求是否可用”。模型的思考协议兼容性应在模型定义中配置后，通过实际对话验证；这样不会把思考参数不兼容误判为模型接口不可用。

### 6.3 生图执行方式（同步 / 异步任务）

🆕 2.6.x：图像模型可声明**执行方式**。缺省是**同步**（旧配置零迁移，行为不变）。

| 执行方式 | 说明 |
| --- | --- |
| 同步生图 | 一次请求直接返回图片（OpenAI Images、Seedream、Gemini、SD WebUI 等既有协议） |
| 异步任务 | 提交任务 → 服务端有界轮询 → 取回图片。适用于"提交返回任务 ID、需要轮询"的图片服务 |

选择"异步任务"后展开受控配置区（可折叠）。所有字段都保存在模型定义里（`image_execution`），**不依赖 Provider 名称自动套用**；两个"预设模板"按钮只是帮你回填表单。

**首期范围（重要）**：

- 仅支持 `image_protocol = openai_images` 的**文生图**；其他协议配 async、以及异步图生图 / mask 编辑（`/images/edits` 是 multipart 表单）会在保存或执行时给出明确错误，不会静默降级。
- 轮询/下载默认只允许 HTTPS；`allow_insecure_http` 仅限本机或受信内网的图片服务（如本地 SD/ComfyUI 反向代理），云 Provider 不要开启。
- 只允许轮询地址来自 Provider `api_base`、`poll_base_url` 或 `extra_allowed_hosts` 里显式登记的主机；跨主机重定向会被拒绝。`extra_allowed_hosts` 支持精确主机名，以及受控的最左侧通配（例如 `*.aliyuncs.com`，只匹配其子域名，不匹配 `aliyuncs.com` 根域）；不支持单独 `*`、中间通配或带协议/路径的写法。
- 任务提交只发生一次；拿到任务 ID 后轮询失败**不会重新提交**（避免重复计费），也不会切换其他模型重试。
- 轮询间隔/总时长/次数有服务端硬上限（30s / 600s / 1000 次），配置只能收紧。

**CCTQ 异步图片 API 样例**：

```json
"image_execution": {
  "mode": "async",
  "async_task": {
    "protocol": "rest_json_task",
    "submit": { "method": "POST", "path": "/v1/images/generations",
                "add_json_fields": { "async": true } },
    "response": { "task_id_path": "$.id", "poll_url_path": "$.poll_url",
                  "pending_status_path": "$.status" },
    "poll": { "method": "GET", "path_template": "/v1/images/tasks/{task_id}",
              "interval_ms": 3000, "timeout_ms": 300000, "max_attempts": 100,
              "pending_statuses": ["queued", "in_progress"],
              "success_statuses": ["completed"], "failure_statuses": ["failed"] },
    "result": { "images_path": "$.result.data", "image_url_path": "$.url",
                "expires_at_path": "$.expires_at", "error_path": "$.error.message" }
  }
}
```

**RightAPI 异步绘图样例**（注意轮询基址与绘图入口分离，站点级地址**不带** `/draw`）：

```json
"image_execution": {
  "mode": "async",
  "async_task": {
    "protocol": "rest_json_task",
    "submit": { "method": "POST", "path": "/v1/images/generations",
                "add_json_fields": { "async": true } },
    "response": { "task_id_path": "$.task_id" },
    "poll": { "method": "GET", "path_template": "/v1/tasks/{task_id}",
              "poll_base_url": "https://www.rightapi.ai",
              "pending_statuses": ["queued", "in_progress", "processing"],
              "success_statuses": ["completed"], "failure_statuses": ["failed"] },
    "result": { "images_path": "$.data", "image_url_path": "$.url" }
  }
}
```

字段路径使用受限的 `$.a.b` 点路径（只允许字母/数字/下划线/连字符，不支持数组下标与通配符）；轮询模板只允许 `{task_id}`、`{poll_url}`、`{model}`、`{request_id}` 四个占位符，其中任务 ID 会按单个路径段编码，避免路径注入。

**测试配置**：配置区里的「测试配置」按钮会在你确认后**真实提交一次生图任务**（可能产生费用），并按结果分类提示：连接/鉴权失败、提交未返回任务 ID、任务查询失败、任务失败、超时、完成但无图片、图片下载/校验失败、完整成功。测试图片只做校验，不落盘、不进入会话历史；页面加载、保存模型、启动应用都不会自动发起测试。

### 6.4 视频模型（2.6.x）

🆕 2.6.x：模型管理页与添加/编辑弹窗提供第三个类型 Tab **「视频模型」**。

添加视频模型时在弹窗中切到「视频模型」Tab，填写：

| 字段 | 说明 |
| --- | --- |
| 视频能力 | 文生视频（t2v）/ 图生视频（i2v）/ 参考生视频（r2v）/ 视频编辑（video_edit）/ 视频延长（extend），至少选一项 |
| 生视频协议 | 首期仅 `dashscope_video`（阿里云百炼视频合成） |
| 每秒成本 | 元/秒（可选）；视频按秒计费，预估成本 = 秒单价 × 时长，用于成本护栏与确认弹窗 |
| 异步任务配置 | 视频 API 只走异步，必须配置提交 / 轮询；点「填入阿里云百炼视频样例」一键回填 |

**注意事项**：

- 请求体按**模型名前缀**分发：`wan3.0-video*`、`happyhorse-*-t2v|-i2v|-r2v|-video-edit`、`MiniMax*`。「实际模型名称」必须命中这些前缀，否则请求会被拒绝。
- 提交路径相对提供商 apiBase，apiBase 请填到**域名根**（如 `https://dashscope.aliyuncs.com`），不要带 `/compatible-mode/v1` 这类对话后缀。
- 结果提取由引擎固定为 `$.output.video_url`，任务成功后视频会**立即下载转存**到工作空间 `uploads/generated-videos/`（视频链接 24 小时后过期）。
- 阿里云百炼的视频 CDN 可能使用不同的阿里云子域名，视频预设会自动填入 `extra_allowed_hosts: ["*.aliyuncs.com"]`；使用其它供应商时请按实际 CDN 域名配置，勿扩大为 `*`。
- 轮询/下载主机白名单、单次不重提交、轮询上限等安全口径与 6.3 生图异步一致。
- 视频生成较慢（分钟级），轮询总超时建议贴近上限 600s。


页面效果（表格展示模型定义，含筛选工具栏）：

![模型管理](guide-images/06-model-management.png)

---

## 7. 选择当前激活模型

**路径**：配置管理 → **提供商**（页面上半部分"当前激活模型"）

| 字段 | 说明 |
| --- | --- |
| 提供商 | 选择要使用的提供商 |
| 模型 | 选择该提供商下的模型定义 |
| 识图模型 | （可选）选择多模态模型用于图片预处理；留空不启用识图 |

选择完成后点击 **「保存」**。

> 📌 这里配置的就是 `agent.model`——系统对话时使用的模型。**必须确保模型管理中已存在对应模型定义**。
>
> 🆕 2.5.0 中"识图模型"对应 `agent.visionModel`，用于需要图片理解能力时的自动转述。
>
> ⚠️ **识图模型是独立模型路由（2.6.x 起）**：`agent.visionModel` 填的是模型管理里的**登记名**，系统会按它反查该模型**自己的提供商与实际模型 ID** 发起识图请求——不会借用对话模型的提供商，也不会把登记名直接当模型 ID 发给上游。因此：
> - 识图模型的登记名必须已在「模型管理」中登记，且勾选了「支持视觉」（supports_vision）；
> - 若识图模型的登记名与上游模型 ID 不同（如登记名 `deepseek-vision`、实际 ID `official-deepseek-v4-flash`），以登记名选择即可，请求体会自动使用实际 ID；
> - 不要把识图模型配成「仅生图」模型（type=image），否则识图转述会被拒绝。

---

## 8. 环境配置（智能体参数）

**路径**：配置管理 → **环境配置**

环境配置采用**左侧分类菜单 + 右侧参数表单**的布局，左侧有搜索框可快速定位配置项。

### 8.1 基本参数

| 配置项 | 说明 |
| --- | --- |
| 最大 Token 数 | 单次对话允许使用的最大 Token 数；越大上下文越长，消耗越多 |
| 温度参数 | 回复随机性，0~2；越低越稳定，越高越发散，建议 0~1 |
| 最大工具迭代次数 | 一次请求中 Agent 连续调用工具的最大轮数 |
| 最大并行工具调用 | 同时进行的工具调用数（2.5.0 新增可配置项） |
| LLM 读取超时（秒） | AI 回复最大等待时间，默认 300 秒 |
| 命令执行超时（秒） | Shell 命令允许运行的最长时间，默认 600 秒（2.5.0 提高） |
| Hook 脚本超时（秒） | Hook 脚本允许运行的最长时间，默认 30 秒 |
| 插件桥接超时（秒） | Node.js 插件桥接请求等待时间，默认 30 秒 |
| 提问超时（分钟） | 等待用户确认/提问的时限（`questionTimeoutMinutes`） |
| 允许主动提问 | 是否允许 Agent 主动向用户提问确认（`askUserEnabled`） |

页面效果（左侧为 8 个分类菜单，右侧为参数表单）：

![环境配置-基本参数](guide-images/08-environments.png)

### 8.2 功能开关

| 配置项 | 说明 |
| --- | --- |
| AI 主动检查 | `heartbeatEnabled` + 间隔（分钟），按周期检查工作区、待办事项和潜在问题；不影响自动记忆整理 |
| 压缩 | `compressionEnabled`，长对话自动压缩；可配保留消息数、触发阈值、Token 占比 |
| 思考 | `thinkingEnabled`，启用思考模式 |
| 反馈 | `feedbackEnabled`，启用自我反馈收集 |
| 提示词优化 | `promptOptimizationEnabled`，启用提示词自动优化 |
| 反思 | `reflectionEnabled`，启用执行反思 |
| 协同 | `collaborationEnabled`，启用多 Agent 协同（2.5.0） |
| 进化间隔（小时） | 进化调度器执行间隔，1~168 小时 |
| 团队经济模式 | `teamEconomyMode`，团队模式绩效经济开关 |

页面效果（功能开关面板）：

![环境配置-功能开关](guide-images/08c-features.png)

### 8.3 Harness 框架

| 配置项 | 说明 |
| --- | --- |
| Harness 开关 | `harnessEnabled`，启用执行框架 |
| 自动路由 | `harnessAutoRouteEnabled`，按任务特征自动选型 |
| 自动路由最低置信度 | 选型器可信度门槛，0~1，默认 0.6 |
| 协同模式 | 指定后强制所有团队任务使用该模式（LOOP / GRAPH / MICROKERNEL / MULTI_AGENT） |
| 微内核 Worker 池 | 并行工作线程数，默认 4 |
| 微内核 Token 预算 | 本轮执行允许的 Token 总量；0 表示不限制 |

页面效果（Harness 框架面板）：

![环境配置-Harness框架](guide-images/08d-harness.png)

### 8.4 运行环境配置

| 配置项 | 说明 |
| --- | --- |
| Node.js 可执行文件完整路径 | 留空使用 PATH 环境变量 |
| Python 可执行文件路径 | AI 执行技能脚本时优先使用此环境；留空使用 PATH |

可点击 **「检测 Node.js / Python」** 按钮验证运行环境是否可用。

### 8.5 市场选择

| 配置项 | 说明 |
| --- | --- |
| 市场来源 | `clawhub`（默认，从 ClawHub 获取 Skill/插件）或 `自定义市场` |
| 自定义市场 URL | 选择"自定义市场"后生效，填写 Skill 注册表 JSON 的完整 URL |

### 8.6 外部服务配置

| 配置项 | 说明 |
| --- | --- |
| 更新检测地址（update.json） | 在线更新源 URL；留空不配置 |
| 自动检查更新 | `autoCheckEnabled`，启动时自动检查 |
| 要求 HTTPS 更新 | `requireHttpsUpdates`，强制 HTTPS 更新源 |
| 允许未签名更新 | `allowUnsignedUpdates`（安全考虑，默认关闭） |
| 反馈服务器地址 | 反馈服务基础 URL；留空不连接 |

### 8.7 安全配置

安全配置收敛为四组设置：

| 配置项 | 说明 |
| --- | --- |
| 授权审批模式 | `approvalMode`：`MANUAL` 手动 / `SMART` 智能（默认）/ `AUTO` 自动 / `FULL_AUTO` 全自动 |
| 文件与工作空间访问 | `fileAccess`：`WORKSPACE_ONLY` 仅工作空间（默认，可申请单次例外）/ `HOST_ACCESSIBLE` 允许工作空间外访问 |
| 命令审批规则 | `commandRules`：结构化列表（名称、启停、匹配方式、匹配内容）；手动、智能和自动模式命中规则时触发一次审批，多条命中合并说明；全自动模式以风险确认替代逐项授权 |
| 安全审计 AI | `auditAi.enabled` + `auditAi.model`：由审计模型代审需要审批的命令与文件变更，执行前先落盘审计记录 |

模式语义：

- **手动**：纯读取直接进行；修改文件、执行命令等有副作用的行为进入审批。
- **智能**：范围内读取、常规文件编辑与已识别低风险命令自动放行；风险不明或高影响操作进入审批。
- **自动**：当前身份与目录范围内的常规操作自动批准；命中规则、越界路径与完整性失败不被跳过。
- **全自动**：完成风险确认后，AI 与子 Agent 的授权请求不再逐项弹窗；身份校验、完整性检查和系统级硬闸门仍生效。

> ⚠️ 目录范围只决定"能访问哪里"，不改变手动、智能和自动模式下的操作授权；开启"允许工作空间外访问"也不会让命中规则的命令跳过审批。全自动模式的逐项授权由风险确认替代。
>
> 🆕 2.5.x 安全配置页不再提供"沙箱后端 / 沙箱不可用时回退 / 网络访问策略 / 完全访问需要审批 / 高危命令需要审批"等旧选项。旧字段仅用于兼容迁移，不参与 v3 策略判定；`sandboxAvailable` 只是执行层能力字段。风险改由可见的命令规则、模式分类与 AI 审计承担。

开启安全审计 AI 后，必须选择已登记且可用的模型路由。需要审批的命令与文件变更会进入 AI 代审，且模型明确允许、审计记录成功落盘后才自动放行；模型拒绝、超时、限流、无法安全脱敏或不可用时转人工。模式已自动放行的操作不经过审计模型，目录例外与范围不可验证的操作始终只由人工决定。主对话输入框上方会显示读取配置、正在审核和转人工等状态。

**审批卡与 AI 代审矩阵（以文件写入/编辑为例，`auditAi` 开启且模型可用时）**

| 审批模式 | 工作空间内 | 工作空间外 · 仅工作空间 | 工作空间外 · 允许外部访问 |
| --- | --- | --- | --- |
| 手动 | 弹卡 → AI 代审 | 弹卡 → 仅人工（目录例外） | 弹卡 → AI 代审 |
| 智能（默认） | 常规编辑自动放行；删除等高影响弹卡 → AI 代审 | 弹卡 → 仅人工（目录例外） | 弹卡 → AI 代审 |
| 自动 | 自动放行 | 弹卡 → 仅人工（目录例外） | 自动放行（含高影响） |
| 全自动 | 不弹卡，风险确认替代 | 不弹卡 | 不弹卡 |

AI 代审 = 模型明确允许且审计记录成功落盘后自动放行，拒绝/不确定/超时/不可用时转人工并在卡上给出摘要；目录例外（`PATH_EXCEPTION_REQUIRED`）与范围不可验证（`SCOPE_UNVERIFIABLE`）在任何模式下都只由人工决定，AI 不能铸造目录例外。
- 审批卡上的「允许当前会话」会登记会话级外部访问授权：同一会话内后续外部文件的普通读取与写入/编辑不再逐次弹卡，也不重复调用审计模型；该授权覆盖本会话派生的整棵执行树，子代理复用同一决策、不再弹卡（§10.1），撤销会话或授权过期立即失效。删除及高风险/风险未知的文件变更、命令与网络操作不在覆盖范围内，仍逐次处理。


“安全审计记录”页面默认查询最近 24 小时，并提供“审批方式”下拉：可筛选 **AI 审批（含转人工）** 或 **人工审批**。工具、规则和审计模型从当前返回记录生成下拉选项；会话、操作/审批 ID、主体支持选择或手动输入。页面顶部的“安全配置”按钮会直接跳转到 **环境配置 → 安全配置**。

页面效果（安全配置面板）：

![环境配置-安全配置](guide-images/08b-security.png)

### 8.8 进化与反思

| 配置项 | 说明 |
| --- | --- |
| 反馈收集 | 启用后收集任务反馈用于自我改进 |
| 提示词优化 | 自动优化 Agent 提示词 |
| 工具反思 | 对工具执行结果进行反思与修复建议 |
| 反思事件保留天数 | `reflection.eventRetentionDays`，异常事件保留时长 |
| 成功率阈值 | `reflection.successRateThreshold`，低于则判定异常 |
| A/B 测试 | `reflection.abTestEnabled`，提示词优化 A/B 对照 |

> 📌 每个分类表单底部有 **「保存」** 按钮（如"保存基本参数"），**仅保存当前菜单中的配置**，切换分类前记得保存。

---

## 9. MCP 配置

**路径**：AI 能力 → **外部工具（MCP）**

### 9.1 总开关

页面顶部有 **MCP 总开关**（`mcpEnabledToggle`），先确保开启。

### 9.2 添加 MCP 服务器

点击「添加服务器」，填写：

| 字段 | 说明 |
| --- | --- |
| 服务器名称 | 自定义名称 |
| 描述 | 备注（可选） |
| 传输类型 | `stdio`（本地进程）或 `sse`（远程 HTTP） |
| 启用 | 是否立即启用 |

**stdio 类型**（本地 MCP 服务）：

| 字段 | 说明 |
| --- | --- |
| 命令 | 可执行程序（如 `npx`、`node`），**必须当前环境可用** |
| 参数 | 命令行参数（如 `-y @modelcontextprotocol/server-filesystem`） |
| 超时（ms） | 请求超时毫秒数 |

**sse 类型**（远程 MCP 服务）：

| 字段 | 说明 |
| --- | --- |
| Endpoint | SSE 服务地址 |
| API Key | 远程服务认证密钥（可选） |

### 9.3 测试连接

添加后使用**测试接口**验证连接和工具发现结果（推荐的验证方式）。

页面效果（MCP 服务器列表）：

![MCP配置](guide-images/09-mcp.png)

---

## 10. 插件与渠道配置

**路径**：AI 能力 → **插件** 与 配置管理 → **通道**

### 10.1 插件管理

GLaDOS Claw 的渠道能力通过 **OpenClaw 插件**提供（非内置固定平台）。2.5.0 插件页分两个区块：

**① 本地插件**：
- 列出所有已扫描的插件及启用状态（名称、版本、类型、状态）
- 支持启用/停用、扫描插件

**② ClawHub 插件市场**：
- 从当前选择的 ClawHub 市场浏览插件
- 下载安装后出现在本地列表，可启用

页面效果（插件列表，含本地插件 + ClawHub 市场）：

![插件管理](guide-images/10a-plugins.png)

> 📌 插件类型含 `hybrid`（混合，如 QQ Bot Node.js 插件）、`builtin` 等。

### 10.2 通道配置

**路径**：配置管理 → **通道**

| 配置项 | 说明 |
| --- | --- |
| 通道 ID | 渠道标识 |
| 启用 | 开关该通道 |
| 插件特定设置 | 各插件的凭据与参数（如 bot token、app id） |

页面效果（通道列表，含 qqbot 等）：

![通道配置](guide-images/10-channels.png)

> ❓ **插件渠道没有启动时**，依次排查：
> 1. 插件是否已扫描/启用
> 2. Node.js 是否可执行
> 3. 渠道 `enabled` 是否为真
> 4. 插件自己的凭据是否正确

---

## 11. 技能与 Skill 市场

**路径**：AI 能力 → **技能** 与 **技能市场**

### 11.1 技能管理

- 列出本地已安装技能（`SKILL.md`）
- 支持安装、编辑、删除技能

页面效果（已安装技能卡片）：

![技能管理](guide-images/11-skills.png)

### 11.2 Skill 市场

- 浏览/搜索 ClawHub 或自定义市场的技能
- 一键安装到本地
- 数据来源受"环境配置 → 市场选择"影响（clawhub / 自定义市场）

页面效果（技能市场列表）：

![技能市场](guide-images/11e-marketplace.png)

---

## 12. Agent 管理与团队

**路径**：AI 能力 → **智能体**

Agent 管理页用于创建和管理**持久化 AI 智能体**——每个智能体拥有独立的工作空间和配置，可并行执行专项任务。

### 12.1 智能体列表

- 搜索智能体名称/描述
- 卡片展示：名称、状态（空闲/运行中）、评分（⭐）、描述
- 显示工具配置（如"全部工具"）与模型/渠道设置

页面效果（智能体卡片网格）：

![Agent管理](guide-images/11a-agents.png)

### 12.2 创建智能体

点击 **「+ 创建智能体」**，填写：

| 字段 | 说明 |
| --- | --- |
| 名称 | 智能体名称（如"代码质量审查官"） |
| 描述 | 职责说明（如"审查 config/session 等模块的代码质量"） |
| 模型 | 使用的模型（可选用主模型或单独指定） |
| 渠道 | 绑定的消息渠道（可选） |
| 工具 | 可用的工具集（全部/部分） |
| 系统提示词 | 角色与行为指令 |

### 12.3 智能体操作

每张卡片支持：查看详情、查看产出、编辑、消息（发起对话）、删除。

### 12.4 团队（群聊）

**路径**：AI 能力 → **智能体**（团队标签）

- 左侧团队列表 + 右侧群聊面板
- 创建团队：指定成员与队长
- 在团队群聊中查看智能体间的实时对话

页面效果（团队列表与群聊）：

![团队管理](guide-images/11b-teams.png)

> 📌 团队功能与"多 Agent 协同"配套：团队定义成员角色，协同任务则编排执行流程。

---

## 13. 多 Agent 协同

**路径**：AI 能力 → **智能体协作**

创建和管理**多 Agent 协同任务**，支持不同协同模式（LOOP / GRAPH / MICROKERNEL / MULTI_AGENT）。

### 13.1 任务列表

表格展示：任务 ID、任务目标、协同模式、状态、创建时间、操作。

页面效果（协同任务列表）：

![多Agent协同](guide-images/11c-collaboration.png)

### 13.2 创建协同任务

- 编写任务目标（描述要多个 Agent 协作完成的工作）
- 选择协同模式
- 提交后由 Harness 框架调度多个智能体并行执行

> 📌 协同任务的核心能力：多个专家角色并行审查/编写，汇总结果。例如"对 GLaDOSClaw 项目进行全面代码审查，四个专家角色并行审查各自模块"。

---

## 14. 成员与权限（团队部署）

**路径**：配置管理 → **成员与权限**

配置 Gateway 的**人类团队登录、角色权限和成员**。启用后，团队成员按角色和权限访问 Gateway。

### 14.1 部署设置

| 配置项 | 说明 |
| --- | --- |
| 启用人类团队模式 | 开启后按角色访问控制 |
| 新成员默认角色 | guest / maintainer / owner |
| Provider 账号回退 | 成员没有个人账号时回退到 Provider 账号 |

### 14.2 角色权限

| 角色 | 权限 |
| --- | --- |
| guest | 查看他人会话（view）、operator.read/write、沙箱 required |
| maintainer | 读写他人会话（write）、operator.approvals（审批） |
| owner | 全部权限 + operator.channels（通道管理） |

页面效果（部署设置 + 角色权限）：

![成员与权限](guide-images/11d-team-deployment.png)

> 📌 修改认证配置后，**请确认至少有一个可用的 owner 账号**，否则可能无法登录。

---

## 15. 定时任务

**路径**：控制 → **定时任务**

### 15.1 添加任务

点击 **「+ 添加任务」**：

| 字段 | 说明 |
| --- | --- |
| 任务内容 | Agent 执行的系统任务描述 |
| 调度方式 | cron 表达式 或 固定间隔 |
| 启用 | 是否立即启用 |

### 15.2 管理任务

- 列表展示所有任务及状态
- 支持编辑、启停、删除
- 点击 **「刷新」** 重新加载任务列表

> 📌 命令行可用 `java -jar ... cron list` 查看任务。

页面效果（定时任务列表）：

![定时任务](guide-images/12-cron.png)

---

## 16. 会话管理

**路径**：控制 → **会话记录**

会话页展示 Web、QQ、微信、钉钉等通道与 AI 的完整对话记录。

| 功能 | 说明 |
| --- | --- |
| 按用户 ID 筛选 | 输入框筛选指定用户 |
| 按通道筛选 | 下拉选择通道 |
| 分页 | 10/20/50/100 条每页 |
| 批量操作 | 勾选后批量删除会话 |

> ⚠️ 删除会话会清除对应对话记录，操作前请确认。

页面效果（会话列表，支持按用户/通道筛选与批量删除）：

![会话管理](guide-images/13-sessions.png)

---

## 17. Token 用量查看

**路径**：配置管理 → **Token 用量**

1. 选择开始日期 → 结束日期
2. 点击 **「刷新」**

页面展示：

- **输入 Token** 总量
- **输出 Token** 总量
- 按模型分组统计
- 按日期分组统计

页面效果（日期范围选择 + 汇总卡片）：

![Token用量](guide-images/14-token-usage.png)

---

## 18. 记忆/梦境（Dreaming）

**路径**：配置管理 → **记忆/梦境**

Dreaming（梦境）是 GLaDOS Claw 的记忆整理机制——在低负载时段自动回顾主对话、整理重要信息，并在之后的交流中记住它们。

页面分为四个视图：**概览 / 记忆库 / 活动与决策 / 设置**。

- **概览**：显示已保存的长期记忆（最近 3 条，按记录时间排序）、自动整理预览（仅评估，不自动保存）、需要你决策的事项与自动策略说明。
- **记忆库**：短期观察、长期记忆与已归档，支持搜索、排序与分页；可「记住这条」、修改、忽略、「改回短期观察」或恢复。
- **活动与决策**：活动记录（对话日记与运行记录）只读回顾；「需要你决策」只列出确实需要你判断的事项（记忆 / 回答方式改进 / 工具修复）。
- **设置**：启用/停用梦境整理、修改整理时间与时区、自动化档位；运行记录与高级参数默认折叠。

页面效果（概览 + 记忆库 + 设置）：

![记忆/梦境](guide-images/14a-dreams.png)

> 📌 当前自动化是**仅预览**模式：满足条件的候选只会被评估并记录原因，不会自动写入长期记忆。
> 默认调度 `0 3 * * *`（每天凌晨 3 点），可在设置里改成「每天 HH:mm + 时区」。

---

## 19. AI 进化审核

**路径**：控制 → **AI 进化审核**

集中审核**工具修复**和 **Prompt 优化**方案，确认后再应用到运行环境。

### 19.1 审核工作台

| 区块 | 内容 |
| --- | --- |
| 待审核修复方案 | 等待确认的工具修复建议 |
| 需要人工确认 | 需人工确认的变更 |
| 健康工具 | 最近调用状态正常的工具 |
| Prompt 方案 | 等待评估或应用的提示词优化 |

### 19.2 工具修复方案

表格展示：工具名、问题、方案、影响度、状态、操作。检查失败原因和修复建议，通过后可应用到对应工具。

页面效果（审核工作台）：

![AI进化审核](guide-images/14b-evolution-review.png)

> 📌 与 `agent.evolution` 配置联动：启用反馈收集/提示词优化后，系统产生的修复与优化建议在此审核，`autoApplyOptimization` 为 false 时默认不自动应用。

---

## 20. 工作空间

工作空间页用于浏览和管理 Agent 的工作空间文件（`~/.glados/workspace/`）：

- 树形目录浏览，支持展开/折叠
- 显示文件大小与修改时间
- 支持查看核心文件（AGENTS.md、SOUL.md、USER.md、IDENTITY.md、PROFILE.md 等）
- 复制文件路径、新建/编辑/删除文件

页面效果：

![工作空间](guide-images/03a-workspace.png)

> 📌 工作空间是默认的文件与命令影响范围。`fileAccess=WORKSPACE_ONLY` 时，工作空间外路径可以申请单次例外；这不是可在安全配置页选择的系统沙箱。

---

## 20.5 AI 生图配置（🆕 2.6.0）

**路径**：对话页 → 输入框下方「聊天 / AI 生图」模式切换；模型级配置在 **模型管理 → 图片 Tab → 执行方式**。

### 双模式与路由

- **聊天模式**：发送消息只走聊天链路，请求体不含生图模型字段；对话模型选择器只列文本与多模态模型。
- **AI 生图模式**：发送只走图片服务（`/api/image/generate` 或任务式 `/api/image/tasks`），不经过聊天模型 / ReAct / 聊天工具链。
- 两种模式共用同一会话与历史时间线，切换不丢历史；历史消息按 `mode=image/image_edit` 渲染模式徽标、提示词与图片，刷新后仍可回放。

### 生图参数

- 操作类型：文生图（T2I）、图生图（I2I）、智能修图（编辑，需要至少一张参考图）。
- 参数：参考图、尺寸/画幅、数量、遮罩、负面提示词。
- 遮罩仅在 `openai_images` 协议且恰好一张参考图时可用；数量越界在提交前拦截；不支持的字段明确拒绝。

### 同步 / 异步执行方式

| 执行方式 | 行为 | 配置位置 |
| --- | --- | --- |
| 同步（默认） | 一次请求等待最终图片结果 | 模型管理 → 图片 Tab → 执行方式 = 同步 |
| 异步（显式启用） | 提交任务 → 有限轮询 → 下载校验 → 返回图片；全局并发闸门与防重复提交保护 | 执行方式 = 异步 + `async_task` 配置 |

异步 `async_task` 支持配置：

- `submit_url` / `poll_url` / `result_path` 等 JSON 路径；
- 轮询间隔（默认 2s，可配置 200ms–30s）；
- 单次生图总等待（默认 300s，硬上限 600s）；
- 最大轮询次数、结果图片数上限（默认/上限 4 张）；
- 图片下载有限重试（仅幂等 GET，最多 3 次）。

> ⚠️ 异步生图是**显式 opt-in**：只有模型级配置明确 `image_execution.mode=async` 且异步配置通过校验时才启用；未配置 async 的同类模型仍走同步。首期异步只支持 T2I，异步 I2I / mask 明确拒绝（`dashscope_mm` 除外，其图生图走 JSON 提交体，异步可用）。

### 生图协议与 dashscope_mm（🆕 2.6.1）

- `dashscope_mm`（阿里云百炼新版多模态协议）：一套 `input.messages[].content[]` 结构覆盖 qwen-image 全系（3.0 / 3.0-pro / 2.1-pro / 2.1-turbo）与 wan2.6-t2i，支持同步与异步、文生图与多图图生图（2.1 系列最多 10 张参考图、3.0 系列最多 3 张）。
- 旧版 `dashscope`（wanx 文生图，wan2.5 及以下）继续保留；`openai_images` 兼容模式可平铺 `negative_prompt` / `seed` / `image` 数组。
- 新参数：`prompt_extend`、`prompt_extend_mode`（`direct`/`agent`）、`enable_thinking`、`seed`、`watermark`；`prompt_extend_mode`/`enable_thinking` 仅 qwen-image，`agent` 仅文生图。
- 模型管理协议下拉选择 `dashscope_mm`；异步需在 `submit.add_headers` 填 `{"X-DashScope-Async":"enable"}`，结果数组用 `filter_path=$.type` + `filter_value=image` 过滤 `choices[].content[]`。

### 图片展示与归属

- 提交即建**占位卡**，阶段事件推进文案；成功后原位替换图片，失败/取消/超时转失败态并可重试。
- 生成结果统一落盘为工作空间文件引用（`uploads/generated-images/`），`GeneratedImageStore` 登记可信 actor 归属；SSE、会话历史与工具结果只保存相对引用与元数据。
- 参考图在任务受理成功后自动清理，任务卡保留参考图摘要；任务创建失败则保留参考图并恢复提示词。

### 安全与限流

- 外部 poll URL / image URL 经 SSRF、跨 host、重定向、私网 IP、非法 task ID 检查。
- 全局同时进行的异步生图任务数有界（默认 4）；同一 task ID 只允许单个活动轮询者。
- 批次图片总字节上限 16 MiB；任务提交后轮询失败不会重复 POST 生图请求。
- 日志只记录关联 ID、任务 ID、状态、耗时与脱敏错误摘录，不包含 API Key、prompt、参考图 Base64 或完整响应体。

## 20.6 AI 视频生成（🆕 2.6.1）

**路径**：对话页 → 输入框下方「视频」模式；模型级配置在 **模型管理 → 视频 Tab**。

- 模型管理新增第三个类型 Tab「视频模型」：填写视频能力（文生视频 t2v / 图生视频 i2v / 参考生视频 r2v / 视频编辑 video_edit / 视频延长 extend，至少选一项）、生视频协议（首期仅 `dashscope_video`）、每秒成本（元/秒，可选）与异步任务配置（点「填入阿里云百炼视频样例」一键回填）。
- 视频协议按模型名前缀分发：`wan3.0-video*`、`happyhorse-*-t2v|i2v|r2v|video-edit`、`MiniMax*`；「实际模型名称」必须命中这些前缀，否则请求被拒绝。
- 视频 API 只走异步（`X-DashScope-Async: enable` 必选），生成较慢（分钟级），轮询总超时建议贴近上限 600s。
- 任务成功后视频**立即下载转存**到工作空间 `uploads/generated-videos/`（MP4 魔数校验 + 200MB 上限），因为供应商视频链接 24 小时后过期（MiniMax 30 天）。
- 对话中也可让 Agent 直接调用 `generate_video` 工具生成视频（支持参考图/视频引用与「上一段视频再改」）；视频任务卡展示占位 → 进度 → `<video>` 播放器，失败可重试，刷新后恢复。
- 成本护栏：确认弹窗展示「预估时长 + 预估成本」（每秒成本 × 时长）；`videoAutoApproveCost`（默认 0 = 一律人工确认）阈值内自动放行；素材组合校验提前拦截，避免浪费高成本上游调用。

## 20.7 本地知识库（🆕 2.6.1）

**路径**：AI 能力 → **本地知识库**

- 首次使用需配置**向量库**与 **Embedding** 两块连接：向量库当前支持 Qdrant，Milvus（含 Zilliz Cloud）/ Weaviate / Chroma / Elasticsearch / OpenSearch / Pinecone / 阿里云 DashVector / 腾讯云 VectorDB 已按统一抽象规划、将分批接入（单活动库，可切换类型，切换后旧库数据不删除）；Embedding 走 OpenAI 兼容协议（填 baseUrl / apiKey / model / dimension）。连接配置默认折叠，首屏让给知识库列表。
- 创建知识库后上传文档入库（`.md/.txt/.markdown`，单份 ≤900KB，支持批量，🆕 支持点「选择文件夹」一次性导入文件夹内的 MD 文件，非 MD/TXT 文件自动跳过并提示数量）；检索为**向量 + 关键词混合检索**（本地倒排索引，`keywordWeight` 可调）。
- 知识库就绪后 Agent 自动获得 `knowledge_base_search` / `knowledge_base_ingest` / `knowledge_base_delete_document` 工具；系统提示会注入知识库目录（库名 + 文档标题，运行时零网络调用）。
- **引用标注**：AI 使用检索内容时在对应内容后标注数字角标 `[1]`（多来源 `[1][2]`），文末附编号来源列表；来自对话上下文或记忆的内容不标注。
- **安全**：入库（replace 模式）与删除文档属于不可逆操作，任何审批模式下都必须人工确认；未配置向量库时知识库功能不可用，但不影响其他功能启动。
- REST 前缀 `/api/knowledge-base`；`/store/test` 支持「先测后存」（用未保存草稿直接测试连接）。

## 20.8 网络工具（🆕 2.6.x）

**路径**：AI 能力 → **网络工具**

- `web_search` / `web_fetch` 两个工具独立配置、允许混搭：搜索可切换 brave / deepseek / 自定义描述符 / none；抓取可切换内置 / deepseek / 自定义描述符。旧配置（直接填 apiKey）向后兼容。
- **自定义接口接入**：用 JSON 描述符描述请求模板、响应映射、鉴权、限流/重试/缓存；「AI 自动接入」支持贴接口文档 URL 或直接粘贴文档，AI 生成描述符草案（标注置信度），干跑预览、填密钥、测试通过后手动启用。
- 内网 API 默认逐次确认，白名单免确认；云元数据地址直接硬禁；已确认地址可查看与撤销。🆕 抓取选「内置」时同样接入该门控：公网直接抓取，本机/局域网目标需确认（仅本次/始终允许），云元数据地址永久硬禁，确认语义与描述符提供方一致。🆕 在**对话里**让 AI 抓取内网地址时，确认改由对话中的审批卡完成（显示具体 `IP:端口`、地址类型与数据会发往哪个模型），点「仅允许这一次」才抓取；全自动模式也不会静默跳过。
- 多步 OAuth、流式、WebSocket、二进制上传无法用描述符表达，需人工开发适配器。

## 20.9 配置加密分享（🆕 2.6.1）

**入口**：提供商页「分享/导入配置」、提供商卡「更多 → 分享此提供商」、知识库页「分享连接配置」；CLI 用 `glados share` 命令（离线可用，不依赖 gateway）。

- 把选中的提供商（自动带出其下模型）、模型定义、向量库与 Embedding 连接导出为**单个 `.gladoss` 加密信封文件**；是否携带 API Key 可选（默认携带）。
- 接收方三条解密路径：应用内「先预览后导入」（失败自动回滚）、CLI `glados share inspect/import/decrypt`、独立单文件 HTML（`share-decrypt.html`，浏览器直接打开，无需安装 GLaDOS）。
- 加密为 AES-256-GCM + PBKDF2（60 万迭代），未知字段/版本整包拒绝；导出接口仅接受本机回环访问，需要管理员权限。
- ⚠️ 口令与文件必须**分渠道**传递（如文件走网盘、口令走即时消息）；没有服务端就没有吊销，唯一补救是轮换 Key；建议为分享单独签发 API Key。

## 20.10 Prompt 优化与对话内生成（🆕 2.6.1）

- **Prompt 优化**：输入框「优化 → 对比 → 确认」流程，确认后才发送；优化记录随消息持久化，刷新后可核对；能力探测接口 `/api/prompt/optimize/status` 决定入口显隐。
- **对话内直接生图/生视频**：Agent 通过 `generate_image` / `generate_video` 工具点名模型生成；费用未知必须先询问或拒绝，`imageAutoApproveCost` / `videoAutoApproveCost`（默认 0）阈值内自动放行。

---

## 21. 在线更新

**路径**：运行维护 → **在线更新**

| 功能 | 说明 |
| --- | --- |
| 更新源 | 来自"环境配置 → 外部服务配置"的 update.json 地址 |
| 检查更新 | 手动触发检查 |
| 下载并安装 | 应用更新包 |

> 🔒 更新过程有签名与 HTTPS 校验（受环境配置控制）。不要为安装第三方包随意关闭这些校验。

页面效果（在线更新）：

![在线更新](guide-images/15-update.png)

---

## 22. 问题反馈

**路径**：帮助 → **问题反馈**

2.5.0 反馈页分三个区块：

| 区块 | 说明 |
| --- | --- |
| 提交反馈 | 填写并提交问题反馈或建议 |
| 我的反馈 | 查看/跟踪自己提交的反馈 |
| 公开反馈 | 浏览公开的反馈与讨论 |

- 反馈服务地址来自"环境配置 → 外部服务配置"

页面效果（问题反馈）：

![问题反馈](guide-images/16-feedback.png)

---

## 23. 用户手册（内置指南）

**路径**：帮助 → **用户手册**

GLaDOS Claw 内置了完整的用户指南，在 Web 控制台内即可查阅：

- 指南概览、快速开始、配置指南、CLI 命令
- 核心运行时：Agent 引擎、消息与渠道、LLM Provider、工具系统、MCP、会话与记忆
- 高级能力：多智能体协同、自我进化、Skills、定时与 AI 主动检查、安全与沙箱、Web 控制台、语音转写、Hooks
- 开发与支持：扩展开发、FAQ

页面效果：

![用户手册](guide-images/03b-guide.png)

---

## 24. 常见问题

### Q1：无法登录 Web 控制台

- 默认凭据是 **onboard 初始化时设置的**用户名/密码
- 升级前旧配置无密码时可能用默认 `admin`/`glados`
- 检查 `gateway.username`/`password`/`passwordHash` 配置
- 若开启了团队模式，确认存在可用的 owner 账号

### Q2：提示没有 API Key / 模型不可用

检查三处是否一致：
1. **提供商配置**：至少一个 Provider 配了 API Key
2. **模型管理**：存在模型定义，且引用的 Provider 名称正确
3. **当前激活模型**：`agent.model` 指向存在的模型定义

### Q3：Gateway 端口被占用

- 修改 `gateway.port` 或释放占用端口
- 控制台端口通常是网关端口 + 1

### Q4：浏览器跨域失败

- 检查 `gateway.corsOrigin`
- 生产环境设置明确 origin，不用 `*`

### Q5：MCP 连接失败

- 检查总开关、单服务开关、传输类型
- stdio 确认 command 可执行；sse 确认 endpoint 可达
- 用控制台测试接口看具体错误

### Q6：工具被拒绝

- 查看应用日志和 Hook 日志
- 检查工作空间路径、命令策略、SSRF 规则、待审批请求
- **不要通过关闭安全策略来排查**

### Q6.1：控制台弹出「AI 需要你的确认」问询弹窗

- 这是 Agent 主动提问（`askUserEnabled`）或安全审批转人工，不是旧的 `requireApprovalForDangerFullAccess` 配置项触发。
- 安全审计 AI 覆盖需要审批的命令与文件变更；目录例外和范围不可验证的操作始终由人工决定，模型拒绝、超时、不可用、无法安全脱敏或审计记录未成功落盘时，系统也会保留人工确认。
- 可在弹窗中允许/拒绝本次操作；也可在“环境配置 → 安全配置”调整审批模式、命令规则和审计 AI。

### Q7：插件渠道没启动

按第 10 节的四步排查法逐项检查。

### Q8：忘了 onboard 设置的 Web 控制台密码

- 直接编辑 `~/.glados/config.json` 中的 `gateway.password`（或 `passwordHash`）
- 重启 gateway 生效

### Q9：智能体/协同任务没反应

- 确认 `agent.collaborationEnabled` 已开启
- 确认多 Agent 协同任务使用的模型可用（模型管理中有定义）
- 查看协同任务列表的状态列（running/completed/failed）

### Q10：记忆/梦境不运行

- 检查 `dreaming.enabled` 是否为 true
- 检查 `dreaming.frequency`（cron 表达式）是否合理
- 梦境在低负载时运行，频率过低可能长期不触发

---

## 附：配置生效规则

| 加载来源 | 优先级 |
| --- | --- |
| 系统环境变量 | 🔺 最高（如 `GLADOS_UPDATE_URL`） |
| `.env` 文件 | ↑ |
| config.json | ↓ |
| 默认值 | 🔻 最低 |

> 📌 通过 Web 控制台编辑会写回 `~/.glados/config.json`。模型、部分 Agent 参数和渠道设置可在运行中刷新；**监听端口、Node 环境或已启动插件通常需重启 Gateway 生效**。


---

## 25. 附录：config.json 全配置项对照表

以下按 config.json 的顶层模块逐一列出配置项、含义、默认值/可选值，以及与 Web 控制台页面的对应关系。

> **说明**：`🔒` 表示敏感字段（API Key、密码），请勿外泄；`[控制台]` 表示可在 Web 控制台对应页面修改。

### 25.1 models —— 模型定义

对应 Web 页面：**配置管理 → 模型管理**

```json
"models": {
  "definitions": {
    "my-model": {
      "provider": "my-provider",
      "model": "model-id",
      "max_context_size": 192000,
      "description": "模型描述（可选）",
      "supports_thinking": true,
      "thinking_protocol": "enable_thinking",
      "thinking_levels": ["default"],
      "thinking_default_level": "default",
      "supports_vision": false,
      "max_concurrency": 4,
      "rpm_limit": 60
    }
  }
}
```

> 全新安装的 `config.json` **不预置任何 Provider 与模型定义**（`providers`、`models.definitions` 均为空，`agent.model` 也为空）。上面的形状是你在「设置 → 模型」里登记一个模型后的样子，不是出厂默认值。

| 配置项 | 含义 | 默认值/可选值 |
| --- | --- | --- |
| `definitions.<名称>.provider` | 该模型所属提供商 | 需对应 `providers` 中的名称 |
| `definitions.<名称>.model` | Provider 侧真实模型 ID | 如 `gpt-4o`、`deepseek-chat` |
| `definitions.<名称>.max_context_size` | 上下文窗口大小（Token） | 192000（按模型） |
| `definitions.<名称>.description` | 模型描述 | 可选 |
| `definitions.<名称>.supports_thinking` | 是否支持思考模式 | true / false |
| `definitions.<名称>.thinking_protocol` | 思考请求协议 | `none`、`reasoning_effort`、`enable_thinking`、`thinking_object`；默认 `none` |
| `definitions.<名称>.thinking_levels` | 模型支持的思考档位 | `reasoning_effort` 通常为 `low`/`medium`/`high`；其它协议通常为 `default`；可自定义 |
| `definitions.<名称>.thinking_default_level` | 默认思考档位 | 留空时使用支持列表的第一个档位 |
| `definitions.<名称>.supports_vision` | 是否支持多模态（识图） | true / false |
| `definitions.<名称>.max_concurrency` | 最大并发请求数 | 默认 4 |
| `definitions.<名称>.rpm_limit` | 每分钟请求数上限 | 可选 |

### 25.2 agent —— Agent 参数

对应 Web 页面：**配置管理 → 环境配置**

```json
"agent": {
  "workspace": "~/.glados/workspace",
  "model": "deepseek-v4-flash",
  "provider": "Doubao",
  "maxTokens": 16384,
  "temperature": 0.7,
  "maxToolIterations": 500,
  "maxParallelToolCalls": 1,
  "llmRequestIntervalMillis": 0,
  "heartbeatEnabled": false,
  "heartbeatIntervalMinutes": 60,
  "restrictToWorkspace": true,
  "compressionEnabled": true,
  "teamEconomyMode": false,
  "thinkingEnabled": false,
  "thinkingLevel": "medium",
  "subagentThinkingEnabled": null,
  "subagentThinkingLevel": "",
  "commandBlacklistEnabled": true,
  "commandBlacklist": [ "删除类", "sudo", "curl | sh", "… 35+ 条" ],
  "security": { ... },
  "readTimeoutSeconds": 300,
  "execTimeoutSeconds": 600,
  "hookTimeoutSeconds": 30,
  "pluginBridgeTimeoutSeconds": 30,
  "nodeExecutablePath": "",
  "pythonExecutablePath": "",
  "mcpToolTimeoutSeconds": 60,
  "compressRetainCount": 10,
  "compressTokenPercentage": 50,
  "evolution": { ... },
  "collaboration": { ... },
  "multiAgent": { ... },
  "harness": { ... },
  "collaborationEnabled": true,
  "feedbackEnabled": true,
  "promptOptimizationEnabled": true,
  "visionModel": "",
  "questionTimeoutMinutes": 5,
  "askUserEnabled": true
}
```

| 配置项 | 含义 | 默认值/可选值 |
| --- | --- | --- |
| `workspace` | 工作空间路径 | `~/.glados/workspace` |
| `model` | 当前激活模型（对话用） | 须在 `models.definitions` 中 |
| `provider` | 当前模型所属提供商 | 须在 `providers` 中 |
| `maxTokens` | 单次对话最大 Token 数 | 16384 |
| `temperature` | 温度（随机性） | 0.7（建议 0~1） |
| `maxToolIterations` | 最大工具迭代次数 | 20（本机配置 500） |
| `maxParallelToolCalls` | 最大并行工具调用数 | 4（本机配置 1） |
| `llmRequestIntervalMillis` | LLM 请求间隔（毫秒） | 1000（本机 0） |
| `heartbeatEnabled` | 启用 AI 主动检查 | false |
| `heartbeatIntervalMinutes` | 主动检查间隔（分钟） | 60（本机 30） |
| `restrictToWorkspace` | 限制在工作空间内 | true |
| `compressionEnabled` | 长对话自动压缩 | true |
| `teamEconomyMode` | 团队绩效经济模式 | false |
| `thinkingEnabled` | 思考模式 | false |
| `thinkingLevel` | 主对话思考档位 | 按当前模型支持的档位选择 |
| `subagentThinkingEnabled` | 子代理思考开关 | null 表示继承主对话开关 |
| `subagentThinkingLevel` | 子代理思考档位 | 空值表示继承主对话档位，并按子代理模型归一化 |
| `approvalMode` | 授权审批模式 | SMART |
| `fileAccess` | 文件与工作空间访问范围 | WORKSPACE_ONLY |
| `commandRules` | 命令审批规则列表 | 见下方默认规则 |
| `auditAi.enabled` / `auditAi.model` | 安全审计 AI 开关与模型路由 | 关闭 / 空 |
| `readTimeoutSeconds` | LLM 读取超时（秒） | 300 |
| `execTimeoutSeconds` | 命令执行超时（秒） | 600 |
| `hookTimeoutSeconds` | Hook 脚本超时（秒） | 30 |
| `pluginBridgeTimeoutSeconds` | 插件桥接超时（秒） | 30 |
| `nodeExecutablePath` | Node.js 可执行文件路径 | 空 = 用 PATH |
| `pythonExecutablePath` | Python 可执行文件路径 | 空 = 用 PATH |
| `mcpToolTimeoutSeconds` | MCP 工具调用超时（秒） | 60 |
| `compressRetainCount` | 压缩后保留消息数 | 10 |
| `compressTokenPercentage` | 压缩后保留 Token 占比（%） | 50 |
| `collaborationEnabled` | 🆕 多 Agent 协同总开关 | true |
| `feedbackEnabled` | 🆕 反馈收集开关 | true |
| `promptOptimizationEnabled` | 🆕 提示词自动优化 | true |
| `visionModel` | 🆕 识图模型（多模态转述） | 空 = 不启用 |
| `questionTimeoutMinutes` | 🆕 提问超时（分钟） | 5（问询弹窗固定超时） |
| `askUserEnabled` | 🆕 允许 Agent 主动提问 | true |

**默认命令审批规则**（可见、可编辑；命中只触发审批，不会硬拒绝）：

| 类别 | 默认项 |
| --- | --- |
| 系统提权 | `sudo`、`su` |
| 批量递归删除 | `rm -rf`、`rm -r` |
| 磁盘操作 | `mkfs`、`fdisk`、`dd` |
| 服务关闭 | `shutdown`、`reboot`、`poweroff` |
| 向外上传 | `curl -F`、`curl -T`、`scp` |

规则匹配是 shell 感知的：管道、`&&`/`;` 复合命令、`sudo`/`env` 包装与
`bash -c "…"` 内联脚本里的程序都会被逐一检查；可选正则匹配上限 256 字符。
删除某条规则只去掉规则层强制审批，模式本身仍可能要求审批。

### 25.3 agent.security —— 安全配置

对应 Web 页面：**配置管理 → 环境配置 → 安全配置**

```json
"security": {
  "approvalPolicyVersion": 3,
  "approvalMode": "SMART",
  "fileAccess": "WORKSPACE_ONLY",
  "commandRules": [
    {
      "id": "rule-system-elevation",
      "name": "系统提权需审批",
      "enabled": true,
      "matchType": "EXECUTABLE",
      "pattern": "sudo",
      "description": "系统权限变更前审查"
    }
  ],
  "auditAi": { "enabled": false, "model": "" }
}
```

| 配置项 | 含义 | 可选值 |
| --- | --- | --- |
| `approvalMode` | 授权审批模式 | `MANUAL` / `SMART`（默认）/ `AUTO` / `FULL_AUTO` |
| `fileAccess` | 文件与工作空间访问 | `WORKSPACE_ONLY`（默认，目录外可申请单次例外）/ `HOST_ACCESSIBLE` |
| `commandRules[].matchType` | 规则匹配方式 | `EXECUTABLE`（程序名/命令结构，默认）/ `REGEX`（兼容旧规则，上限 256 字符） |
| `commandRules[].enabled` | 规则启停 | true / false |
| `auditAi.enabled` | 安全审计 AI 开关 | false（默认）；开启时必须选择可用模型 |
| `auditAi.model` | 审计模型路由 | 已登记的模型名，复用现有 Provider 配置 |

审计 AI 的行为边界：审查命中规则、模式要求审批或使用内联解释器的命令，以及模式要求审批的文件写入/编辑；没有可校验路径、范围不可验证或路径在用户未放开（WORKSPACE_ONLY）范围外时不进入审计；
输入会先脱敏（API key、Token、密码不会进入模型请求）；只接受受限枚举 JSON；
超时/限流/模型不可用/无法安全脱敏/AI 无法明确允许一律转人工，绝不自动放行；代批记录先落盘再执行。

旧的 `sandboxMode`、`sandboxBackend`、`applicationFallback`、`networkPolicy`、`requireApprovalFor*`、`allowWorkspaceOutsideAccess` 和 `applicationGuard` 仅保留兼容迁移，不再参与 v3 策略判定；`sandboxAvailable` 不属于配置文件字段。

### 25.4 agent.evolution —— 进化与反思

对应 Web 页面：**配置管理 → 环境配置 → 进化与反思**

```json
"evolution": {
  "evolutionIntervalHours": 6,
  "feedbackEnabled": false,
  "feedbackRetentionDays": 30,
  "implicitFeedbackEnabled": true,
  "toolSuccessWeight": 0.3,
  "retryPenaltyWeight": 0.2,
  "sessionLengthWeight": 0.1,
  "promptOptimizationEnabled": false,
  "optimizationStrategy": "SELF_REFINE",
  "optimizationIntervalHours": 24,
  "adoptionThreshold": 0.7,
  "autoApplyOptimization": false,
  "optimizationTemperature": 0.3,
  "optimizationMaxTokens": 2048,
  "maxHistoryVersions": 10,
  "selfRefineSessionCount": 5,
  "reflection": { ... },
  "anyEvolutionEnabled": true
}
```

| 配置项 | 含义 | 默认值 |
| --- | --- | --- |
| `evolutionIntervalHours` | 进化调度执行间隔（小时） | 6 |
| `feedbackEnabled` | 启用反馈收集 | false |
| `feedbackRetentionDays` | 反馈保留天数 | 30 |
| `implicitFeedbackEnabled` | 隐式反馈（工具成功/重试/会话长度） | true |
| `toolSuccessWeight` | 工具成功率权重 | 0.3 |
| `retryPenaltyWeight` | 重试惩罚权重 | 0.2 |
| `sessionLengthWeight` | 会话长度权重 | 0.1 |
| `promptOptimizationEnabled` | 提示词自动优化 | false |
| `optimizationStrategy` | 优化策略 | `SELF_REFINE` |
| `optimizationIntervalHours` | 优化间隔（小时） | 24 |
| `adoptionThreshold` | 采纳阈值（0~1） | 0.7 |
| `autoApplyOptimization` | 优化结果自动应用 | false |
| `optimizationTemperature` | 优化用温度 | 0.3 |
| `optimizationMaxTokens` | 优化最大 Token | 2048 |
| `maxHistoryVersions` | 历史版本保留数 | 10 |
| `selfRefineSessionCount` | 自精炼会话数 | 5 |
| `anyEvolutionEnabled` | 🆕 任一进化能力总开关 | true |

`reflection`（反思）：

| 配置项 | 含义 | 默认值 |
| --- | --- | --- |
| `enabled` | 反思开关 | false |
| `eventRetentionDays` | 事件保留天数 | 7 |
| `captureRawArgs` | 记录原始参数 | true |
| `detectionWindowMinutes` | 异常检测窗口（分钟） | 30 |
| `successRateThreshold` | 成功率阈值 | 0.6 |
| `minSampleCount` | 最小样本数 | 5 |
| `burstFailureCount` | 突发失败计数阈值 | 3 |
| `tailFailureCount` | 连续尾部失败阈值 | 3 |
| `reflectionIntervalHours` | 反思执行间隔（小时） | 24 |
| `maxSamplesPerReflection` | 每次反思样本上限 | 10 |
| `reflectionTemperature` | 反思温度 | 0.3 |
| `reflectionMaxTokens` | 反思最大 Token | 1024 |
| `reflectionModel` | 反思用模型（可指定） | 空 = 主模型 |
| `autoApproveLowImpact` | 自动批准低影响项 | true |
| `autoApproveImpactBelow` | 自动批准影响阈值 | 0.2 |
| `abTestEnabled` | A/B 测试开关 | false |
| `abTestTrafficRatio` | A/B 流量比例 | 0.1 |
| `abObservationHours` | A/B 观察时长（小时） | 24 |

### 25.5 agent.collaboration / multiAgent / harness —— 团队与框架

对应 Web 页面：**配置管理 → 环境配置 → Harness 框架**、**AI 能力 → 智能体协作**

```json
"collaboration": {
  "enabled": true,
  "defaultMaxRounds": 3,
  "defaultConsensusThreshold": 0.6,
  "timeoutMs": 0,
  "roleTemplates": {}
},
"multiAgent": {
  "agentsDir": "agents",
  "teamsDir": "teams",
  "pollIntervalMs": 1000,
  "maxConcurrentAgents": 10,
  "maxQueueSize": 500
},
"harness": {
  "enabled": true,
  "autoRouteEnabled": false,
  "autoRouteConfidenceThreshold": 0.6,
  "defaultArchitecture": null,
  "workerPoolSize": 4,
  "budgetTokens": 0,
  "selectorWeights": {}
}
```

| 配置项 | 含义 | 默认值 |
| --- | --- | --- |
| `collaboration.enabled` | 团队协同总开关 | true |
| `collaboration.defaultMaxRounds` | 默认最大协商轮数 | 3 |
| `collaboration.defaultConsensusThreshold` | 默认共识阈值（0~1） | 0.6 |
| `collaboration.timeoutMs` | 协同超时（毫秒），0=不限 | 0 |
| `multiAgent.agentsDir` | Agent 定义目录 | `agents` |
| `multiAgent.teamsDir` | 团队定义目录 | `teams` |
| `multiAgent.pollIntervalMs` | 轮询间隔（毫秒） | 1000 |
| `multiAgent.maxConcurrentAgents` | 最大并发 Agent 数 | 10 |
| `multiAgent.maxQueueSize` | 消息队列上限 | 500 |
| `harness.enabled` | Harness 框架开关 | true |
| `harness.autoRouteEnabled` | 自动路由 | false |
| `harness.autoRouteConfidenceThreshold` | 自动路由最低置信度 | 0.6 |
| `harness.defaultArchitecture` | 强制协同模式（`LOOP`/`GRAPH`/`MICROKERNEL`/`MULTI_AGENT`） | 空 = 动态选型 |
| `harness.workerPoolSize` | 微内核 Worker 池 | 4 |
| `harness.budgetTokens` | 微内核 Token 预算，0=不限 | 0 |
| `harness.selectorWeights` | 选型器权重 | {} |

### 25.6 providers —— 提供商凭据

对应 Web 页面：**配置管理 → 提供商**

> 全新安装**不会**自动生成任何提供商（历史版本预置的 `example-provider`、`dashscope` 及其模型样例已移除）；下面的条目需要你在控制台或桌面引导里自行添加。

```json
"providers": {
  "deepseek": {
    "apiKey": "sk-...",        // 🔒 敏感
    "apiBase": "https://api.deepseek.com",
    "displayName": "DeepSeek"
  },
  "dashscope": {
    "apiKey": "sk-...",        // 🔒 敏感
    "apiBase": "https://dashscope.aliyuncs.com/compatible-mode/v1",
    "displayName": "阿里云"
  }
}
```

| 配置项 | 含义 | 说明 |
| --- | --- | --- |
| `<名称>.apiKey` | 🔒 API 密钥 | Web 界面保存后只显示掩码 |
| `<名称>.apiBase` | OpenAI 兼容接口地址 | 如 `https://api.deepseek.com` |
| `<名称>.displayName` | 界面显示名 | 可选 |

常见提供商示例（2.5.0 支持多个）：

| 提供商 | API Base | 说明 |
| --- | --- | --- |
| `deepseek` | `https://api.deepseek.com` | DeepSeek 官方 |
| `Doubao` | `https://ark.cn-beijing.volces.com/api/plan/v3` | 火山引擎豆包 |
| `dashscope` | `https://dashscope.aliyuncs.com/compatible-mode/v1` | 阿里云百炼 |
| `OpenRouter` | `https://openrouter.ai/api/v1` | OpenRouter 聚合 |
| `RightCode` | `https://rightapi.ai/codex/v1` | GPT 代理 |
| `RightCode-grok` | `https://rightapi.ai/grok/v1` | Grok 代理 |
| `cctq-gpt` | `https://www.cctq.ai/v1` | 中转 |

### 25.7 gateway —— Web 网关

对应 Web 页面：**配置管理 → 环境配置 → 安全配置**（部分）

```json
"gateway": {
  "host": "127.0.0.1",
  "port": 10086,
  "username": "admin",
  "password": "你的密码",       // 🔒 敏感，明文
  "passwordHash": "pbkdf2$...", // 🔒 敏感，哈希（推荐）
  "corsOrigin": "*",
  "rateLimitPerMinute": 0,
  "sessionTimeoutMinutes": 720,
  "sessionIdleTimeoutMinutes": 60,
  "maxConcurrentStreams": 4,
  "authEnabled": true,
  "rateLimitEnabled": false
}
```

| 配置项 | 含义 | 默认值 |
| --- | --- | --- |
| `host` | 监听地址 | `127.0.0.1`（仅本机） |
| `port` | 网关端口 | 10086 |
| `username` | 控制台用户名 | admin（onboard 可改） |
| `password` | 🔒 控制台密码（明文） | onboard 设置 |
| `passwordHash` | 🔒 密码哈希（生产推荐） | 有值时优先于 password |
| `corsOrigin` | 跨域来源 | `*`（生产应收窄） |
| `rateLimitPerMinute` | 每分钟请求限流 | 0 = 不限 |
| `sessionTimeoutMinutes` | 会话超时（分钟） | 720 |
| `sessionIdleTimeoutMinutes` | 空闲超时（分钟） | 60 |
| `maxConcurrentStreams` | 最大并发流 | 4 |
| `authEnabled` | 启用认证 | true |
| `rateLimitEnabled` | 启用限流 | false |

> ⚠️ `host` 为 `127.0.0.1` 时只能本机访问；需要局域网/外网访问请改为 `0.0.0.0` 并**务必先设置强密码 + 收窄 CORS**。

### 25.8 channels —— 通道状态

对应 Web 页面：**配置管理 → 通道**

```json
"channels": {
  "qqbot": {
    "enabled": true,
    "appKey": "...",      // 🔒 渠道插件自己的字段
    "appSecret": "...",   // 🔒
    "name": "QQ 机器人",
    "appId": "...",       // 🔒
    "clientSecret": "...",// 🔒
    "dmPolicy": "ACCEPT",
    "groupPolicy": "ACCEPT",
    "systemPrompt": "...",
    "markdownSupport": true,
    "audioFormatPolicy": "TEXT_ONLY",
    "transcodeEnabled": true,
    "urlDirectUpload": true,
    "upgradeUrl": "",
    "upgradeMode": "MANUAL"
  }
}
```

| 配置项 | 含义 | 说明 |
| --- | --- | --- |
| `<通道>.enabled` | 通道启用开关 | true / false |
| `<通道>.*` | 各插件自定义字段 | 凭据、策略等由插件决定 |

> 📌 通道的实际可用字段随插件变化，以插件文档为准。常见字段：`appId`/`appSecret`（QQ 开放平台）、`dmPolicy`/`groupPolicy`（私聊/群聊策略）、`markdownSupport`（是否支持 Markdown）等。

### 25.9 tools —— 工具配置

对应 Web 页面：**配置管理 → 环境配置**（相关项）

```json
"tools": {
  "web": {
    "search": {
      "apiKey": "sk-...",   // 🔒 搜索服务密钥
      "maxResults": 5
    }
  },
  "skills": {
    "registries": [
      { "name": "官方", "repo": "...", "description": "...", "enabled": true }
    ],
    "allowGlobalSearch": true,
    "githubToken": "ghp_..."  // 🔒 可选
  }
}
```

| 配置项 | 含义 | 默认值 |
| --- | --- | --- |
| `web.search.apiKey` | 🔒 联网搜索 API 密钥 | 空 = 搜索不可用 |
| `web.search.maxResults` | 搜索返回条数 | 5 |
| `skills.registries` | 技能注册表列表 | 官方源 |
| `skills.allowGlobalSearch` | 允许全局搜索技能 | true |
| `skills.githubToken` | 🔒 GitHub Token（安装私有技能用） | 可选 |

### 25.10 mcpServers —— MCP 服务器

对应 Web 页面：**AI 能力 → 外部工具（MCP）**

```json
"mcpServers": {
  "enabled": true,
  "servers": [
    {
      "name": "filesystem",
      "description": "文件系统",
      "type": "stdio",
      "command": "npx",
      "args": ["-y", "@modelcontextprotocol/server-filesystem"],
      "endpoint": "",
      "apiKey": "",
      "timeout": 30,
      "enabled": true
    }
  ]
}
```

| 配置项 | 含义 | 说明 |
| --- | --- | --- |
| `enabled` | MCP 总开关 | true / false |
| `servers[].name` | 服务器名称 | 唯一 |
| `servers[].type` | 传输类型 | `stdio` / `sse` |
| `servers[].command` | 启动命令（stdio） | 须当前环境可执行 |
| `servers[].args` | 命令参数（stdio） | 数组 |
| `servers[].endpoint` | SSE 地址（sse） | 远程服务 URL |
| `servers[].apiKey` | 🔒 远程认证密钥（sse） | 可选 |
| `servers[].timeout` | 超时（秒） | 30 |
| `servers[].enabled` | 单服务器开关 | true |

### 25.11 update —— 在线更新

对应 Web 页面：**运行维护 → 在线更新** / **环境配置 → 外部服务配置**

```json
"update": {
  "updateUrl": "",
  "autoCheckEnabled": false,
  "allowInsecureHttp": false,
  "trustedSigningPublicKey": null,
  "allowUnsignedUpdates": false,
  "trustedDownloadHosts": []
}
```

| 配置项 | 含义 | 默认值 |
| --- | --- | --- |
| `updateUrl` | update.json 地址 | 空 = 不配置更新 |
| `autoCheckEnabled` | 启动自动检查更新 | false |
| `allowInsecureHttp` | 允许 HTTP 更新源 | false（安全） |
| `trustedSigningPublicKey` | 可信签名公钥 | null |
| `allowUnsignedUpdates` | 允许未签名更新包 | false（安全） |
| `trustedDownloadHosts` | 可信下载主机白名单 | [] |

> ⚠️ `updateUrl` 使用 HTTP 时，必须把 `allowInsecureHttp` 设为 `true`，否则校验必然失败。

### 25.12 marketplace —— Skill 市场

对应 Web 页面：**配置管理 → 环境配置 → 市场选择**

```json
"marketplace": {
  "source": "clawhub",
  "customUrl": ""
}
```

| 配置项 | 含义 | 可选值 |
| --- | --- | --- |
| `source` | 市场来源 | `clawhub`（默认）/ `custom` |
| `customUrl` | 自定义市场 URL | 仅 source=custom 时生效 |

### 25.13 externalServices —— 外部服务

对应 Web 页面：**配置管理 → 环境配置 → 外部服务配置**

```json
"externalServices": {
  "feedbackServerUrl": "http://127.0.0.1:10087"
}
```

| 配置项 | 含义 | 默认值 |
| --- | --- | --- |
| `feedbackServerUrl` | 反馈服务基础 URL | `http://127.0.0.1:10087` |

### 25.14 socialNetwork —— 社交网络（可选）

```json
"socialNetwork": {
  "enabled": false,
  "endpoint": "",
  "agentId": "",
  "apiKey": "",
  "agentName": "",
  "agentDescription": ""
}
```

| 配置项 | 含义 | 默认值 |
| --- | --- | --- |
| `enabled` | 社交网络发布开关 | false |
| `endpoint` | 发布接口地址 | 空 |
| `agentId` / `apiKey` | 🔒 认证信息 | 空 |
| `agentName` / `agentDescription` | 对外展示名称/描述 | 空 |

### 25.15 team —— 团队权限（🆕 2.5.0 新增）

对应 Web 页面：**配置管理 → 成员与权限**

```json
"team": {
  "enabled": false,
  "defaultRole": "guest",
  "users": {},
  "roles": {
    "guest": {
      "sessionsOthers": "view",
      "agents": [],
      "scopes": ["operator.read", "operator.write"],
      "sandbox": "required"
    },
    "maintainer": {
      "sessionsOthers": "write",
      "agents": [],
      "scopes": ["operator.read", "operator.write", "operator.approvals"],
      "sandbox": "inherit"
    },
    "owner": {
      "sessionsOthers": "write",
      "agents": [],
      "scopes": ["operator.read", "operator.write", "operator.approvals", "operator.channels"],
      "sandbox": "inherit"
    }
  },
  "coAuthor": { "enabled": false, "emailDomain": "" },
  "providerAccountFallback": true
}
```

| 配置项 | 含义 | 默认值 |
| --- | --- | --- |
| `enabled` | 人类团队模式开关 | false |
| `defaultRole` | 新成员默认角色 | `guest` |
| `users` | 成员账号映射 | {} |
| `roles.guest.sessionsOthers` | guest 查看他人会话权限 | `view` |
| `roles.guest.scopes` | guest 操作范围 | operator.read/write |
| `roles.guest.sandbox` | guest 沙箱策略 | `required` |
| `roles.maintainer.sessionsOthers` | maintainer 他人会话权限 | `write` |
| `roles.maintainer.scopes` | maintainer 操作范围 | + operator.approvals |
| `roles.owner.scopes` | owner 操作范围 | + operator.channels |
| `coAuthor.enabled` | 协同作者开关 | false |
| `coAuthor.emailDomain` | 协同作者邮箱域 | 空 |
| `providerAccountFallback` | 无个人账号时回退 Provider 账号 | true |

> 📌 三种角色：**guest**（只读，沙箱强制）、**maintainer**（可写+审批）、**owner**（全权限+通道管理）。

### 25.16 dreaming —— 记忆梦境（🆕 2.5.0 新增）

对应 Web 页面：**配置管理 → 记忆/梦境**

```json
"dreaming": {
  "enabled": true,
  "frequency": "0 3 * * *",
  "model": "",
  "phases": {
    "deep": {
      "maxPromotedSnippetTokens": 160,
      "maxPriorEntryLossFraction": 0.25
    }
  },
  "lane2": {
    "enabled": false,
    "timeoutMs": 8000,
    "maxResults": 6,
    "model": ""
  }
}
```

| 配置项 | 含义 | 默认值 |
| --- | --- | --- |
| `enabled` | Dreaming 总开关 | true |
| `frequency` | 调度频率（cron） | `0 3 * * *`（每天 3 点） |
| `model` | 梦境整理用模型 | 空 = 主模型 |
| `phases.deep.maxPromotedSnippetTokens` | 晋升片段最大 Token | 160 |
| `phases.deep.maxPriorEntryLossFraction` | 先验条目最大损失比例 | 0.25 |
| `lane2.enabled` | 第二通道（快速检索）开关 | false |
| `lane2.timeoutMs` | 第二通道超时（毫秒） | 8000 |
| `lane2.maxResults` | 第二通道最大结果数 | 6 |
| `lane2.model` | 第二通道模型 | 空 = 主模型 |

> 📌 Dreaming 在低负载时段对记忆做结构化整理：把临时记忆晋升为长期记忆（主题文件），并对历史会话做回填。默认每天 3 点运行。

### 25.17 knowledgeBase —— 本地知识库（🆕 2.6.1）

对应 Web 页面：**AI 能力 → 本地知识库**（推荐用页面配置，含「先测后存」连接测试）

```json
"knowledgeBase": {
  "enabled": true,
  "store": { "type": "qdrant", "url": "http://127.0.0.1:6333", "apiKey": "" },
  "embedding": { "protocol": "openai-compatible", "baseUrl": "https://…", "apiKey": "", "model": "text-embedding-…", "dimension": 1024 },
  "chunking": { "maxChars": 800, "overlap": 120 },
  "retrieval": { "topK": 5, "threshold": 0.35, "keywordWeight": 0.3 }
}
```

| 配置项 | 含义 | 默认值/可选值 |
| --- | --- | --- |
| `enabled` | 本地知识库总开关 | false |
| `store.type` | 向量库类型（单活动库） | 当前注册 `qdrant`；`milvus` / `weaviate` / `chroma` / `elasticsearch` / `opensearch` / `pinecone` / `dashvector` / `tencent-vdb` 按描述符抽象分批接入 |
| `store.url` / `store.apiKey` | 向量库连接地址与密钥 | 按所选库填写 |
| `embedding.protocol` | Embedding 协议 | `openai-compatible` |
| `embedding.baseUrl/apiKey/model/dimension` | Embedding 服务连接与维度 | 维度须与所选向量库集合一致 |
| `chunking.maxChars / overlap` | 文档分段长度与重叠 | 800 / 120 |
| `retrieval.topK / threshold / keywordWeight` | 检索条数、相似度阈值、关键词权重 | 5 / 0.35 / 0.3 |

> 📌 未配置向量库时知识库功能不可用，但不影响其他功能启动。入库（replace）与删除文档属于不可逆操作，任何审批模式下都强制人工确认。

> 📌 与视频/生图成本护栏相关的 Agent 参数：`agent.imageAutoApproveCost`、`agent.videoAutoApproveCost`（元，默认 0 = 一律人工确认；预估成本在阈值内时自动放行）。

---

### 附：快速定位表（配置项 → 控制台页面）

| 想改什么 | 去哪里改 |
| --- | --- |
| 接入哪个大模型 / API Key | 配置管理 → 提供商 |
| 模型名、上下文、并发、RPM | 配置管理 → 模型管理 |
| 对话用哪个模型 | 配置管理 → 提供商 → 当前激活模型 |
| Token、温度、超时、黑名单 | 配置管理 → 环境配置 → 基本参数 / 安全配置 |
| AI 主动检查、压缩、思考、进化 | 配置管理 → 环境配置 → 功能开关 / 进化与反思 |
| 多 Agent 协同开关 | 配置管理 → 环境配置 → 功能开关（协同） |
| Harness / 团队协同 | 配置管理 → 环境配置 → Harness 框架 |
| Node / Python 环境 | 配置管理 → 环境配置 → 运行环境配置 |
| Skill 市场来源 | 配置管理 → 环境配置 → 市场选择 |
| 在线更新 / 反馈 | 配置管理 → 环境配置 → 外部服务配置 |
| MCP 服务器 | AI 能力 → 外部工具（MCP） |
| 插件渠道 | AI 能力 → 插件 / 配置管理 → 通道 |
| Agent / 团队 | AI 能力 → 智能体 |
| 多 Agent 协同任务 | AI 能力 → 智能体协作 |
| 团队登录 / 角色权限 | 配置管理 → 成员与权限 |
| 记忆整理 / 晋升 | 配置管理 → 记忆/梦境 |
| 工具修复 / Prompt 审核 | 控制 → AI 进化审核 |
| 工作空间文件 | 运行维护 → 工作空间 |
| 本地知识库 / 向量库 / Embedding | AI 能力 → 本地知识库（`knowledgeBase` 节点） |
| 网络搜索 / 抓取提供方与自定义 API | AI 能力 → 网络工具 |
| 视频模型与每秒成本 | 配置管理 → 模型管理 → 视频 Tab |
| 配置加密分享 / 导入 | 提供商页「分享/导入配置」、CLI `glados share` |
| 登录密码 / 端口 / CORS | 编辑 `~/.glados/config.json` 的 `gateway` 节点 |

---

*文档版本：2026-10-20 · 适用 GLaDOS Claw 2.6.1 · 依据当前源码、Web 页面模板与回归测试整理*
