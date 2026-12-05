package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import lombok.RequiredArgsConstructor;
import lombok.Getter;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 子代理生成工具 - 支持同步（subagent as tool）和异步（fire-and-forget）两种模式。
 * 
 * 默认同步模式：子代理执行完毕后将实际结果作为 tool_result 返回给主 Agent，
 * 主 Agent 可基于结果继续推理。
 * 
 * 异步模式（async=true）：子代理在后台运行，立即返回确认信息，
 * 完成后通过 MessageBus 通知主 Agent。
 */
@RequiredArgsConstructor
public class SpawnTool implements Tool, ToolContextAware, StreamAwareTool, ExecutionContextAware {

    @Getter
    private final SubagentManager manager;
    private final ThreadLocal<String> originChannel = ThreadLocal.withInitial(() -> "cli");
    private final ThreadLocal<String> originChatId = ThreadLocal.withInitial(() -> "direct");
    // Empty means the authoritative execution context supplies the owner.
    // Web requests may override it with the authenticated gateway actor.
    private final ThreadLocal<String> ownerActor = new ThreadLocal<>();
    private final Map<String, String> sessionOwners = new ConcurrentHashMap<>();
    /** 流式回调（用于输出子代理执行过程） */
    private final ThreadLocal<LLMProvider.EnhancedStreamCallback> streamCallback = new ThreadLocal<>();
    private final ThreadLocal<AgentExecutionContext> executionContext = new ThreadLocal<>();

    @Override
    public String name() {
        return "spawn";
    }

    @Override
    public String description() {
        return "派生一个独立的子代理来执行指定任务。支持两种执行模式：\n" +
               "- sync（默认）: 阻塞等待子代理完成并返回完整结果。当你需要基于子代理的输出继续推理、做决策或组合多个结果时使用。\n" +
               "- async: 子代理在后台运行，立即返回确认信息，完成后通过消息通知。适合耗时较长且不需要立即使用结果的后台任务。\n" +
               "可使用 mode=sync、background 或 auto 明确选择模式；auto 仅在明确声明无需当前轮结果时选择后台，否则保守同步等待；mode 与 async 同时传入且含义冲突时会拒绝。\n" +
               "适用场景：将复杂任务拆分为独立子任务、需要隔离上下文的专项处理、并行处理多个独立子问题。";
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", "object");

        Map<String, Object> properties = new LinkedHashMap<>();

        Map<String, Object> task = new LinkedHashMap<>();
        task.put("type", "string");
        task.put("description", "子代理要执行的任务描述。应包含清晰的目标、必要的上下文信息和期望的输出格式，使子代理能独立完成任务而无需额外澄清。");
        properties.put("task", task);

        Map<String, Object> label = new LinkedHashMap<>();
        label.put("type", "string");
        label.put("description", "任务的简短标签（3-10字），用于在执行过程中标识和显示该子任务。例如：'代码审查'、'数据分析'。");
        properties.put("label", label);

        Map<String, Object> async = new LinkedHashMap<>();
        async.put("type", "boolean");
        async.put("description", "执行模式。false（默认）: 同步阻塞，等待子代理完成并返回结果，适合需要基于结果继续推理的场景。true: 异步后台运行，立即返回确认信息，适合耗时的后台任务。");
        async.put("default", false);
        properties.put("async", async);

        Map<String, Object> mode = new LinkedHashMap<>();
        mode.put("type", "string");
        mode.put("enum", List.of("sync", "background", "auto"));
        mode.put("description", "明确的执行模式。sync 等待结果；background 立即返回 taskId；auto 需要配合 requiresResult=false 才后台执行，否则保守同步等待。与 async 同时使用时必须语义一致。");
        properties.put("mode", mode);

        Map<String, Object> requiresResult = new LinkedHashMap<>();
        requiresResult.put("type", "boolean");
        requiresResult.put("description", "仅用于 mode=auto：true 表示当前推理依赖子代理结果，false 表示可独立后台运行。省略时按 true 处理。");
        properties.put("requiresResult", requiresResult);

        params.put("properties", properties);
        params.put("required", List.of("task"));

        return params;
    }

    /**
     * 设置生成上下文
     */
    public void setContext(String channel, String chatId) {
        this.originChannel.set(channel != null ? channel : "cli");
        this.originChatId.set(chatId != null ? chatId : "direct");
    }

    /** Sets the authenticated actor for task ownership checks in the Gateway. */
    public void setOwnerActor(String actor) {
        if (actor == null || actor.isBlank()) ownerActor.remove(); else ownerActor.set(actor);
    }

    public void clearOwnerActor() {
        ownerActor.remove();
    }

    /** Propagates the authenticated owner into session scheduler/parallel-tool workers. */
    public void setOwnerForSession(String sessionKey, String actor) {
        if (sessionKey == null || sessionKey.isBlank()) return;
        if (actor == null || actor.isBlank()) sessionOwners.remove(sessionKey);
        else sessionOwners.put(sessionKey, actor);
    }

    public void clearOwnerForSession(String sessionKey) {
        if (sessionKey != null) sessionOwners.remove(sessionKey);
    }

    @Override
    public void setChannelContext(String channel, String chatId) {
        setContext(channel, chatId);
        String owner = sessionOwners.get(channel + ":" + chatId);
        if (owner != null) ownerActor.set(owner);
    }

    @Override
    public void clearChannelContext() {
        originChannel.remove();
        originChatId.remove();
    }

    /**
     * 设置流式回调，用于输出子代理的执行过程。
     * 
     * @param callback 流式回调，可为 null
     */
    @Override
    public void setStreamCallback(LLMProvider.EnhancedStreamCallback callback) {
        if (callback == null) streamCallback.remove(); else streamCallback.set(callback);
    }

    @Override
    public void setExecutionContext(AgentExecutionContext context) {
        if (context == null) executionContext.remove(); else executionContext.set(context);
    }

    @Override
    public String execute(Map<String, Object> args) throws ToolException {
        try {
            String task = (String) args.get("task");
            if (task == null || task.isEmpty()) {
                return "错误: 任务参数是必需的";
            }

            String label = (String) args.get("label");
            if (manager == null) {
                return "错误: 子代理管理器未配置";
            }

            boolean hasAsync = args.containsKey("async") && args.get("async") != null;
            boolean async = Boolean.TRUE.equals(args.get("async"));
            String mode = args.get("mode") == null ? null : String.valueOf(args.get("mode")).trim().toLowerCase();
            if (mode != null && !mode.isBlank() && !mode.equals("sync")
                    && !mode.equals("background") && !mode.equals("auto")) {
                return "错误: mode 必须是 sync、background 或 auto";
            }
            boolean requiresResult = !args.containsKey("requiresResult")
                    || Boolean.TRUE.equals(args.get("requiresResult"));
            String effectiveMode = resolveEffectiveMode(mode, async, requiresResult);
            if (mode != null && !mode.isBlank() && hasAsync) {
                boolean asyncEffective = "background".equals(effectiveMode);
                if (asyncEffective != async) {
                    return "错误: mode、requiresResult 与 async 参数冲突，请只保留一种一致的执行模式";
                }
            }
            AgentExecutionContext context = executionContext.get();
            if (context == null) {
                throw new ToolException("Subagent execution context is unavailable");
            }
            String effectiveOwner = ownerActor.get();
            if (effectiveOwner == null || effectiveOwner.isBlank()) effectiveOwner = context.actorId();

            if (async) {
                return manager.spawn(task, label, originChannel.get(), originChatId.get(), effectiveOwner, context);
            }
            if ("background".equals(mode)) {
                return manager.spawn(task, label, originChannel.get(), originChatId.get(), effectiveOwner, context);
            }
            if ("auto".equals(mode)) {
                return manager.spawnAuto(task, label, originChannel.get(), originChatId.get(), effectiveOwner,
                        context, requiresResult, streamCallback.get());
            }
            return manager.spawnAndWaitStream(task, label, streamCallback.get(), context, effectiveOwner,
                    originChannel.get(), originChatId.get());
        } finally {
            executionContext.remove();
            ownerActor.remove();
        }
    }

    private static String resolveEffectiveMode(String mode, boolean async, boolean requiresResult) {
        if ("auto".equals(mode)) return requiresResult ? "sync" : "background";
        if ("background".equals(mode) || async) return "background";
        return "sync";
    }
}
