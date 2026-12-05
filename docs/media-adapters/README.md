# 媒体适配包

生图、视频接入使用同一份适配声明。普通用户只需要选择适配包、供应商连接和模型 ID；请求与轮询字段由适配包作者维护。已有模型继续兼容原协议和执行配置。

## Desktop 使用入口

1. 设置 → 模型 → **导入适配包**：粘贴 JSON 或选本地文件，先检查再导入。导入和检查不会生成图片/视频。
2. 添加/编辑供应商：填写 **API 地址、API Key、默认媒体适配包**。API 地址必须对应媒体接口，未必与聊天兼容接口相同。一个供应商连接代表一个根地址；地址不同的媒体服务应另建连接。
3. 供应商卡片 → **接入生图 / 接入视频**：选适配包及操作，填模型 ID；供应商默认适配包会在类型匹配时自动选中。费用可选填。
4. 对话 → 生图/视频 → 选模型：数量、时长、枚举、布尔值等按绑定声明显示，高级参数折叠。图片素材可选择首帧、尾帧或参考图用途。当前 Desktop 上传入口支持图片和单个 MP4；声明中的音频、文件、链接等角色可通过代码适配器/请求对象接入，尚无专用 Desktop 上传控件。
5. **管理适配包**：导出或删除。仍被模型或供应商引用的包不能删除。模型编辑界面显示当前固定版本，点击 **更新绑定到已安装版本** 后保存才采用新声明。

代码插件应先在插件管理中安装、启用；导入其描述 JSON 本身不会安装或执行插件。

## 适配包作者

`schemaVersion: 1`，`id` 是稳定标识，`version` 使用 SemVer。改内容必须改版本；模型及已提交任务保存完整声明快照。支持三种扩展方式：

| kind | 适用场景 | 扩展内容 |
| --- | --- | --- |
| http | 同步/异步 HTTP API、转售接口 | 参数、上传、提交、轮询、结果、取消 |
| workflow | ComfyUI 等 API 格式工作流 | workflow 对象、JSON Pointer 输入绑定、节点依赖、同一 HTTP 流程 |
| plugin | 签名、特殊鉴权、自定义 SDK 等复杂协议 | 插件注册 describe/prepare/submit/query/outputs/cancel |

示例见本目录 examples。它们是接入模板，路径、模型及工作流节点需按实际服务调整；未进行真实供应商付费验证。原始 ComfyUI 编辑器导出不是完整适配包，需要 API 格式工作流和字段绑定。

每个 `operations` 条目声明 `mediaType: image|video`、`tasks`、`parameters`、`inputs`。参数支持 string/integer/number/boolean/enum，以及 required/defaultValue/min/max/maxLength/advanced。提示词参数名为 `prompt`。内置规范名包括 count/size/negativePrompt/seed/duration/resolution/ratio；其他参数原样放在请求的 `options` 中，禁止与顶层标准输入重复。

素材角色包括 referenceImages/firstFrame/lastFrame/referenceVideo/referenceAudio/video/file/link/mask；每项可声明 min/max/maxBytes/mimeTypes。`exclusiveInputs` 声明互斥组。只有声明的参数、角色、类型及范围才允许发往服务。

### 流程与模板

- `prepare`：最多 16 步；`form`+`files` 可上传 multipart；files 的值须解析为 base64 data URL，不读取任意本地路径。
- `submit`：JSON 请求或 multipart。没有 poll 时将提交响应直接解析为结果。
- `poll`：GET/HEAD，声明状态路径、pending/success/failure、间隔及次数。`taskIdPath` 从提交响应提取 ID。
- `result`：可选的结果查询；`cancel`：可选的供应商取消请求。
- `probe`：可选 GET/HEAD。Desktop“检查配置”只执行此探测；未声明时仅做静态检查。
- `outputsPath`：可指向一个 URL/base64/data URL 或它们的数组；支持 `$.data[*].url`。工作流历史支持 `$.${task.id}.outputs.*.images[*]`。不支持过滤表达式或递归查询。
- 结构化产物可配置 `outputUrlTemplate`，例如 `/view?filename=${output.filename}&subfolder=${output.subfolder}&type=${output.type}`。
- `outputEncoding: auto|url|base64|data_url`；视频目前保存为 MP4，图片检查 PNG/JPEG/WebP/GIF 文件头。

模板可用 `${input.prompt}`、`${model}`、`${steps.upload.id}`、`${task.id}`、`${task.response.some_field}`、`${workflow}`、`${requestId}`。整段占位符保留 JSON 类型，字段缺失时省略对象键；混合文本缺失时报告错误。URL 中插值逐值编码。有限转换为 `|multiply:1000`、`|base64`、`|json`；不执行脚本或 shell。

为了恢复原任务，poll/cancel 仅能引用 task/model/requestId；result 还可引用 steps.poll。提交响应中需要恢复的字段用 task.response 引用，快照上限 64KB。工作流查询在任务未进入历史时，可通过 poll.missingStatus 显式声明一个 pending 状态。

### 任务和连接

凭证由供应商连接提供，包内不要嵌入密钥。常见鉴权用 authHeader/authPrefix，复杂鉴权使用代码插件。API 根地址与模型 ID 来自用户配置，包可跨供应商连接复用。跨主机下载地址需在 allowedHosts 声明；凭证只发送给配置的供应商源站，结果下载不附带凭证。

任务在提交前与得到供应商任务 ID 后落恢复快照，包含固定版本、原供应商名/地址、模型 ID、requestId 和任务信息，不包含供应商密钥。网络中断且提交结果不明时不自动重复生成。有任务 ID 的失败任务可点击 **查询原任务结果**，重启后也只查询、下载原任务，不重新上传或提交。没有任务 ID 时无法自动找回，请核对供应商记录。恢复使用当前密钥，要求原供应商地址仍相同；插件恢复要求原插件及相同描述版本仍可用。

HTTP 请求附带稳定的 Idempotency-Key，但去重效果取决于服务端支持，不能保证所有供应商实现幂等。取消总会停止本地等待；服务端是否停止由其 cancel 实现决定。

## API

均复用模型管理的认证：

- GET/POST `/api/models/media-adapters`：列出/导入。
- POST `/api/models/media-adapters/validate`：静态校验；可传 `{package, operation, model, input}` 得到脱敏、零网络预览。
- GET/DELETE `/api/models/media-adapters/{id}`：导出/引用保护删除。
- 模型新增/编辑传 `mediaAdapter: {id, operation}`；`refreshMediaAdapter: true` 显式采用已安装版本。
- 供应商新增/编辑传 `mediaAdapterId` 设置默认值。
- 图片/视频任务请求传 `options: {...}`；视频图片素材用途通过 `imageRole` 选择。聊天工具 `generate_video` 使用 `reference_role` 指定首帧、尾帧、参考图或视频用途，省略时优先采用绑定声明中的必填角色。
- POST `/api/image/tasks/{id}/recover`、`/api/video/tasks/{id}/recover` 查询原任务。

本次没有实现从 cURL/OpenAPI 自动生成适配包、远程适配包市场、插件任意版本并存。代码插件仍采用现有插件安装和生命周期管理。
