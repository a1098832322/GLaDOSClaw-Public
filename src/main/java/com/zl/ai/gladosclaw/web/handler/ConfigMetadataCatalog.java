package com.zl.ai.gladosclaw.web.handler;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Single source of truth for user-facing configuration explanations. */
final class ConfigMetadataCatalog {
    private ConfigMetadataCatalog() {}

    static List<Map<String, Object>> catalog() {
        List<Map<String, Object>> fields = new ArrayList<>();
        add(fields, "conversation.model", "model", "默认模型", "对话与模型行为", "string", "当前对话使用的模型", "影响新建对话和团队默认模型", "模型配置", true, "热生效", "无");
        add(fields, "conversation.temperature", "temperature", "生成随机度", "对话与模型行为", "number", "控制回答的稳定程度", "数值越高结果越发散", "Agent 配置默认值", true, "热生效", "0 到 2");
        add(fields, "conversation.llmRequestIntervalMillis", "llmRequestIntervalMillis", "模型请求间隔", "对话与模型行为", "integer", "限制连续模型请求之间的最短间隔", "降低触发服务商限流的概率，但会增加等待", "Agent 配置默认值", true, "热生效", "0 表示不额外等待；毫秒");
        add(fields, "conversation.visionModel", "visionModel", "识图模型", "对话与模型行为", "string", "处理图片输入时使用的模型", "空值表示使用主模型或不启用独立识图模型", "Agent 配置默认值", true, "热生效", "模型必须由提供商支持");
        add(fields, "conversation.subagentModel", "subagentModel", "子代理模型", "对话与模型行为", "string", "新创建的子代理使用的模型", "空值继承主模型；只影响新任务，运行中的任务保留启动时模型快照", "Agent 配置默认值", true, "仅新任务", "模型必须由提供商支持；不会自动扩大工具权限");
        add(fields, "conversation.thinkingEnabled", "thinkingEnabled", "主对话思考", "对话与模型行为", "boolean", "按当前模型声明的协议启用思考", "只有模型支持且声明了请求协议时才会发送思考参数", "Agent 配置默认值", true, "热生效", "模型能力不满足时自动禁用");
        add(fields, "conversation.thinkingLevel", "thinkingLevel", "主对话思考强度", "对话与模型行为", "string", "选择当前模型支持的思考档位", "不同模型的档位集合由模型定义决定", "Agent 配置默认值", true, "热生效", "必须匹配当前模型支持的档位；运行时会归一化");
        add(fields, "conversation.subagentThinkingEnabled", "subagentThinkingEnabled", "子代理思考", "对话与模型行为", "boolean", "独立控制新子代理是否启用模型思考", "空值继承主对话开关；模型能力仍会在运行时约束", "Agent 配置默认值", true, "仅新任务", "模型能力不满足时自动禁用");
        add(fields, "conversation.subagentThinkingLevel", "subagentThinkingLevel", "子代理思考强度", "对话与模型行为", "string", "选择子代理模型支持的思考档位", "子代理模型切换后会按其声明的档位重新归一化", "Agent 配置默认值", true, "仅新任务", "必须匹配子代理模型支持的档位；空值继承主对话档位");
        add(fields, "tools.maxToolIterations", "maxToolIterations", "工具调用轮数", "工具与运行环境", "integer", "限制一轮对话最多连续调用工具的次数", "影响任务完成率和 Token 消耗", "Agent 配置默认值", true, "热生效", "必须大于 0");
        add(fields, "tools.readTimeoutSeconds", "readTimeoutSeconds", "模型读取超时", "工具与运行环境", "integer", "等待模型返回内容的最长时间", "超时会结束本次请求，不会伪造成功", "Agent 配置默认值", true, "热生效", "秒；必须大于 0");
        add(fields, "tools.execTimeoutSeconds", "execTimeoutSeconds", "命令执行超时", "工具与运行环境", "integer", "命令超过此时间仍未结束时终止等待", "影响构建、测试等长任务", "Agent 配置默认值", true, "热生效", "秒；必须大于 0");
        add(fields, "tools.hookTimeoutSeconds", "hookTimeoutSeconds", "Hook 脚本超时", "工具与运行环境", "integer", "Hook 执行允许等待的最长时间", "超时会结束 Hook，但不改变主任务的已记录结果", "Agent 配置默认值", true, "热生效", "秒；必须大于 0");
        add(fields, "tools.subagentMaxExecutionMinutes", "subagentMaxExecutionMinutes", "子代理最长执行时间", "工具与运行环境", "integer", "子代理开始执行后允许使用的最长时间，不包含排队时间", "耗时较长的代码分析、测试和文档整理可适当调大；运行中的任务保留启动时快照", "Agent 配置默认值", true, "仅新任务", "分钟；1 到 120 的整数；默认 20");
        add(fields, "memory.compressionEnabled", "compressionEnabled", "自动压缩对话", "记忆与自动维护", "boolean", "上下文过长时整理旧消息", "减少上下文占用，但摘要可能丢失细节", "Agent 配置默认值", true, "热生效", "关闭不会删除历史");
        add(fields, "memory.compressRetainCount", "compressRetainCount", "压缩后保留消息数", "记忆与自动维护", "integer", "自动压缩后保留的最近消息条数", "数值越大上下文更完整，也会占用更多 Token", "Agent 配置默认值", true, "热生效", "必须为正数");
        add(fields, "memory.compressIntensity", "compressIntensity", "对话压缩强度", "记忆与自动维护", "string", "控制自动压缩摘要的详细程度", "强度越高摘要越完整，但会占用更多 Token", "Agent 配置默认值", true, "热生效", "可选：CONCISE、BALANCED、DETAILED");
        add(fields, "memory.compressTokenPercentage", "compressTokenPercentage", "Token 压缩阈值", "记忆与自动维护", "integer", "历史 Token 占上下文窗口的比例达到此值时触发压缩检查", "比例越低越早压缩，比例越高越节省摘要次数", "Agent 配置默认值", true, "热生效", "百分比；1 到 95");
        add(fields, "memory.heartbeatEnabled", "heartbeatEnabled", "AI 主动检查", "记忆与自动维护", "boolean", "按周期主动检查工作区、待办事项和潜在问题", "会产生后台模型调用和资源消耗；关闭不会影响自动记忆整理，也不会删除历史", "Agent 配置默认值", true, "热生效", "关闭后不再自动执行主动检查");
        add(fields, "memory.heartbeatIntervalMinutes", "heartbeatIntervalMinutes", "主动检查间隔", "记忆与自动维护", "integer", "两次主动检查之间的分钟数", "周期越短检查越频繁，资源消耗越高；不影响 Dreaming 记忆整理计划", "Agent 配置默认值", true, "热生效", "分钟；必须大于 0");
        add(fields, "memory.feedbackEnabled", "feedbackEnabled", "反馈收集", "记忆与自动维护", "boolean", "是否收集对话和工具调用的质量反馈", "影响后续优化数据，不会自动修改提示词", "Evolution 配置默认值", true, "热生效", "关闭不会删除已有反馈");
        add(fields, "memory.promptOptimizationEnabled", "promptOptimizationEnabled", "Prompt 优化", "记忆与自动维护", "boolean", "是否生成 Prompt 优化候选", "候选仍需人工审批才会应用，可能增加分析消耗", "Evolution 配置默认值", true, "热生效", "关闭不会撤销已应用版本");
        add(fields, "memory.reflectionEnabled", "reflectionEnabled", "工具反思", "记忆与自动维护", "boolean", "是否分析工具失败并生成修复候选", "可能增加分析消耗；候选不会自动越过人工审批", "Evolution 配置默认值", true, "热生效", "关闭不会删除历史方案");
        add(fields, "memory.evolutionIntervalHours", "evolutionIntervalHours", "进化分析周期", "记忆与自动维护", "integer", "两次进化分析任务之间的小时数", "周期越短分析越频繁，消耗越高", "Evolution 配置默认值", true, "热生效", "小时；1 到 168");
        add(fields, "harness.teamBudgetTokens", "harnessTeamBudgetTokens", "团队 Token 预算", "团队与任务执行", "integer", "限制 Harness 团队一轮执行的 Token 总量", "0 表示不限制；过小可能提前结束", "Harness 配置默认值", true, "热生效", "0 或正数");
        add(fields, "harness.resourceConflictPolicy", "harnessResourceConflictPolicy", "团队资源冲突策略", "团队与任务执行", "enum", "控制团队任务请求同一资源时的处理方式", "拒绝、排队或串行执行会影响任务等待时间", "Harness 配置默认值", true, "热生效", "REJECT/QUEUE/SERIAL");
        add(fields, "harness.modelMaxRequests", "harnessModelMaxRequests", "模型请求次数预算", "团队与任务执行", "integer", "限制单个任务可发起的模型请求次数", "0 表示不设独立上限，但仍受总预算和最大迭代数约束", "Harness 配置默认值", true, "热生效", "0 或正数");
        add(fields, "harness.modelTokenBudget", "harnessModelTokenBudget", "模型 Token 阶段预算", "团队与任务执行", "integer", "限制单个任务模型请求累计 Token", "仅阻止后续模型请求，不伪造回滚已发生的调用", "Harness 配置默认值", true, "热生效", "0 或正数");
        add(fields, "harness.toolMaxCalls", "harnessToolMaxCalls", "工具调用次数预算", "团队与任务执行", "integer", "限制单个任务工具调用次数", "达到上限后拒绝后续工具派发", "Harness 配置默认值", true, "热生效", "0 或正数");
        add(fields, "harness.toolExecutionBudgetMs", "harnessToolExecutionBudgetMs", "工具累计执行预算", "团队与任务执行", "integer", "限制单个任务工具累计执行时长", "已运行的工具不会被伪造中断，后续调用会停止", "Harness 配置默认值", true, "热生效", "毫秒；0 或正数");
        add(fields, "harness.retryMax", "harnessRetryMax", "阶段重试次数预算", "团队与任务执行", "integer", "限制空响应等恢复重试次数", "耗尽后保留失败结果和审计信息", "Harness 配置默认值", true, "热生效", "0 或正数");
        add(fields, "harness.modelRequestTimeoutMs", "harnessModelRequestTimeoutMs", "单次模型请求超时", "团队与任务执行", "integer", "限制单次模型请求最长等待时间", "超时进入 MODEL_TIMEOUT，不伪造成功", "Harness 配置默认值", true, "热生效", "毫秒；0 表示跟随 Provider 默认值");
        add(fields, "harness.approvalTimeoutMs", "harnessApprovalTimeoutMs", "单次审批等待预算", "团队与任务执行", "integer", "限制单次人工审批最长等待时间", "到期后审批不能继续生效", "Harness 配置默认值", true, "热生效", "毫秒；0 表示不设独立上限");
        add(fields, "harness.approvalTotalBudgetMs", "harnessApprovalTotalBudgetMs", "累计审批等待预算", "团队与任务执行", "integer", "限制任务全部审批累计等待时间", "耗尽后不再发起新的审批等待", "Harness 配置默认值", true, "热生效", "毫秒；0 表示不设独立上限");
        add(fields, "harness.enabled", "harnessEnabled", "启用 Harness", "团队与任务执行", "boolean", "是否启用统一任务分解与执行框架", "关闭后不会自动选型，但已有团队记录不被删除", "Harness 配置默认值", true, "热生效", "关闭不会删除团队任务");
        add(fields, "harness.autoRouteEnabled", "harnessAutoRouteEnabled", "自动选型路由", "团队与任务执行", "boolean", "是否根据任务特征自动选择协同架构", "关闭后沿用现有团队处理流程", "Harness 配置默认值", true, "热生效", "需同时启用 Harness");
        add(fields, "harness.autoRouteConfidenceThreshold", "harnessAutoRouteConfidenceThreshold", "自动路由置信度", "团队与任务执行", "number", "自动采用协同架构所需的最低置信度", "门槛越高越保守，低于门槛会回退到默认流程", "Harness 配置默认值", true, "热生效", "0 到 1");
        add(fields, "harness.defaultArchitecture", "harnessDefaultArchitecture", "默认协同架构", "团队与任务执行", "enum", "没有动态选型时使用的执行架构", "固定架构会改变团队任务的调度方式", "Harness 配置默认值", true, "热生效", "空值或 LOOP/GRAPH/MICROKERNEL/MULTI_AGENT");
        add(fields, "harness.workerPoolSize", "harnessWorkerPoolSize", "Harness Worker 池", "团队与任务执行", "integer", "微内核架构可同时运行的工作线程数", "并发越高资源占用越高", "Harness 配置默认值", true, "热生效", "1 到 32");
        add(fields, "security.approvalMode", "security.approvalMode", "授权审批模式", "安全与授权", "enum", "决定一个操作如何被授权：手动逐项确认、自动在范围内自动批准、全自动在风险确认后自动放行授权请求", "全自动会放行 AI 与子 Agent 的授权请求，不再逐项弹窗；身份校验、完整性和系统级硬闸门仍生效。沙箱仅限制写入范围，不限制读取", "安全配置默认值", true, "热生效", "MANUAL/AUTO/FULL_AUTO；默认 AUTO（旧 SMART 已并入 AUTO）");
        add(fields, "security.fileAccess", "security.fileAccess", "文件与工作空间访问", "安全与授权", "enum", "只决定可访问哪些目录，不改变审批严格程度", "仅工作空间时目录外路径可申请单次例外；允许外部访问只放宽 where，读写仍需按模式授权", "安全配置默认值", true, "热生效", "WORKSPACE_ONLY/HOST_ACCESSIBLE；默认 WORKSPACE_ONLY");
        add(fields, "security.commandRules", "security.commandRules", "命令审批规则", "安全与授权", "list", "命中任意启用规则即触发一次审批，多条命中合并说明", "手动和自动模式中命中规则会触发审批；全自动模式由全局风险确认替代逐项审批", "安全配置默认值", true, "热生效", "每条规则包含名称、启停、匹配方式（程序名/正则）与匹配表达式；正则上限 256 字符");
        add(fields, "security.maxPendingApprovalsPerRoot", "security.maxPendingApprovalsPerRoot", "同根任务待审批上限", "安全与授权", "number", "同一根执行树同时挂起的审批卡上限；达到后暂停该根的新派发，不影响其他根任务", "暂停只阻止新卡，已开卡不受影响；处理完既有卡片或显式恢复后继续派发；阈值范围 1-100", "安全配置默认值", true, "热生效", "整数 1-100；默认 3");
        add(fields, "security.auditAi.enabled", "security.auditAi.enabled", "安全审计 AI", "安全与授权", "boolean", "开启后由审计模型代审合资格的命令与文件变更，并留下完整审计记录", "开启时必须选择可用的模型路由；审计模型无工具执行权限，也不能扩大可访问目录", "安全配置默认值", true, "热生效", "默认关闭");
        add(fields, "security.auditAi.model", "security.auditAi.model", "审计模型路由", "安全与授权", "string", "审计 AI 使用的模型路由", "复用现有 Provider/模型管理，不需要重复填写 API key；保存配置不会自动发起付费请求", "安全配置默认值", true, "热生效", "必须已登记且可用；未选择时不能保存开启状态");
        add(fields, "integration.marketSelection", "marketSelection", "技能市场来源", "集成与服务", "enum", "选择技能目录来源", "影响技能搜索、下载和同步请求", "市场配置默认值", true, "热生效", "clawhub/custom");
        add(fields, "integration.customMarketplaceUrl", "customMarketplaceUrl", "自定义市场 URL", "集成与服务", "url", "自定义技能注册表地址", "服务端会代表本程序访问该地址，只应填写信任的 HTTPS 地址", "市场配置默认值", true, "热生效", "仅在自定义市场模式使用");
        add(fields, "integration.updateUrl", "updateUrl", "更新服务地址", "集成与服务", "url", "检查更新和下载更新元数据的地址", "影响更新来源；HTTPS 强制策略仍会校验", "Update 配置默认值", true, "需重启", "生产环境建议 HTTPS");
        add(fields, "integration.autoCheckEnabled", "autoCheckEnabled", "自动检查更新", "集成与服务", "boolean", "是否周期性检查新版本", "关闭后仍可手动检查，不会删除已安装版本", "Update 配置默认值", true, "热生效", "关闭不会卸载更新");
        add(fields, "integration.allowInsecureHttp", "allowInsecureHttp", "允许 HTTP 更新源", "集成与服务", "boolean", "是否允许使用未加密的 HTTP 更新地址", "降低更新传输保护，生产环境不建议开启", "Update 配置默认值", true, "热生效", "高风险设置");
        add(fields, "integration.allowUnsignedUpdates", "allowUnsignedUpdates", "允许未签名更新", "集成与服务", "boolean", "是否允许跳过更新包签名校验", "会显著降低供应链保护，仅适用于受控测试环境", "Update 配置默认值", true, "热生效", "高风险设置");
        add(fields, "integration.feedbackServerUrl", "feedbackServerUrl", "反馈服务地址", "集成与服务", "url", "质量反馈提交到的服务地址", "影响反馈数据发送目标，不会发送配置密钥", "External Services 配置默认值", true, "热生效", "留空表示不提交");
        add(fields, "account.teamEconomyMode", "teamEconomyMode", "团队省 Token 模式", "账户与共享", "boolean", "使用精简的团队协作上下文", "降低成本但可能减少协作上下文细节", "Agent 配置默认值", true, "热生效", "关闭不会删除团队记录");
        return fields;
    }

    static List<String> categories() {
        return List.of("对话与模型行为", "工具与运行环境", "记忆与自动维护", "团队与任务执行",
                "安全与授权", "集成与服务", "账户与共享");
    }

    private static void add(List<Map<String, Object>> fields, String id, String key, String name,
                            String category, String type, String meaning, String effect,
                            String source, boolean editable, String activation, String constraints) {
        Map<String, Object> field = new LinkedHashMap<>();
        field.put("id", id);
        field.put("key", key);
        field.put("name", name);
        field.put("category", category);
        field.put("type", type);
        field.put("meaning", meaning);
        field.put("effect", effect);
        field.put("scope", category);
        field.put("defaultSource", source);
        field.put("emptySemantics", constraints);
        field.put("constraints", constraints);
        field.put("source", source);
        field.put("editable", editable);
        field.put("activation", activation);
        field.put("risk", category.contains("安全") ? "可能改变访问或审批范围；仍受身份权限和硬隔离约束" : "请结合影响范围调整");
        fields.add(field);
    }
}
