package com.zl.ai.gladosclaw.tools;

import java.util.List;
import java.util.Locale;

/** Registration-time security contract for tool side effects. */
public record ToolCapability(
        List<String> capabilities,
        SideEffectType sideEffectType,
        boolean supportsCancellation,
        boolean supportsIdempotency,
        boolean requiresSandbox,
        NetworkBehavior networkBehavior,
        String approvalAdapter) {
    public ToolCapability {
        capabilities = capabilities == null ? List.of() : List.copyOf(capabilities);
        sideEffectType = sideEffectType == null ? SideEffectType.UNKNOWN : sideEffectType;
        networkBehavior = networkBehavior == null ? NetworkBehavior.UNKNOWN : networkBehavior;
        approvalAdapter = approvalAdapter == null ? "" : approvalAdapter;
    }

    public boolean declared() { return sideEffectType != SideEffectType.UNKNOWN && !capabilities.isEmpty(); }
    public static ToolCapability unknown() {
        return new ToolCapability(List.of(), SideEffectType.UNKNOWN, false, false, true, NetworkBehavior.UNKNOWN, "");
    }

    /** Conservative declarations for built-in tools registered through the legacy API. */
    public static ToolCapability forBuiltIn(String toolName) {
        String name = toolName == null ? "" : toolName.toLowerCase(Locale.ROOT);
        return switch (name) {
            case "read_file", "view_image", "list_dir", "search_code", "token_usage", "query_token_usage" ->
                    new ToolCapability(List.of("read"), SideEffectType.READ_ONLY, true, true,
                            false, NetworkBehavior.NONE, "operation");
            case "write_file", "edit_file", "local_file_url" ->
                    new ToolCapability(List.of("read", "write"), SideEffectType.FILE_WRITE, true, true,
                            false, NetworkBehavior.NONE, "operation");
            case "exec" ->
                    new ToolCapability(List.of("execute"), SideEffectType.PROCESS, true, true,
                            true, NetworkBehavior.GUARDED, "operation");
            case "web_fetch", "web_search" ->
                    new ToolCapability(List.of("network", "read"), SideEffectType.READ_ONLY, true, true,
                            true, NetworkBehavior.GUARDED, "operation");
            // 本地知识库检索：只读，但底层会调用外部 Qdrant/embedding 服务，
            // 与 web_search 同一档次语义，不标 NONE（2.6.x 本地知识库与向量库对接）。
            case "knowledge_base_search" ->
                    new ToolCapability(List.of("network", "read"), SideEffectType.READ_ONLY, true, true,
                            true, NetworkBehavior.GUARDED, "operation");
            // 本地知识库清单/读取（3.0.x 双轨）：只读本地 Catalog 与 .kwi 分段存储，
            // 不触达向量库或 embedding，因此声明 NetworkBehavior.NONE 而不是 GUARDED。
            case "knowledge_base_list", "knowledge_base_read" ->
                    new ToolCapability(List.of("read"), SideEffectType.READ_ONLY, true, true,
                            false, NetworkBehavior.NONE, "operation");
            // 知识库写入/替换：本地文件读取 + 向量库/embedding 网络写入。替换会删除旧分段，
            // 因此按 FILE_WRITE 副作用登记并始终经过 OperationApproval。
            case "knowledge_base_ingest" ->
                    new ToolCapability(List.of("network", "read", "write"), SideEffectType.FILE_WRITE,
                            true, true, true, NetworkBehavior.GUARDED, "operation");
            // 知识库文档删除：不可逆，但仍然是知识库数据面操作（非整库删除）。
            case "knowledge_base_delete_document" ->
                    new ToolCapability(List.of("read", "delete", "network"), SideEffectType.FILE_WRITE,
                            true, true, true, NetworkBehavior.GUARDED, "operation");
            case "message", "social_network" ->
                    new ToolCapability(List.of("external-send"), SideEffectType.EXTERNAL, true, true,
                            true, NetworkBehavior.EXTERNAL, "operation");
            // FR-BOT-M04：显式文件外发，与 message 同级的外部副作用语义。
            case "send_file" ->
                    new ToolCapability(List.of("external-send", "read"), SideEffectType.EXTERNAL, true, true,
                            true, NetworkBehavior.EXTERNAL, "operation");
            // 生图：prompt/参考图会发往外部或本地生图服务，并可能计费，因此按外部副作用登记，
            // 未授权时仍走既有审批策略。取消/重试语义未完善前不得声明支持：
            // 取消无法可靠中止底层生图，重试会重复生成并产生重复费用（BUG-IMG-001）。
            case "generate_image" ->
                    new ToolCapability(List.of("network", "external-send"), SideEffectType.EXTERNAL,
                            false, false, true, NetworkBehavior.EXTERNAL, "operation");
            // 生视频：prompt/参考图/源视频发往外部视频合成服务并按秒计费，成本远高于生图，
            // 与 generate_image 同口径按外部副作用登记；取消/重试语义未完善前不声明支持，
            // 失败必须人工重试（需求 VGI-14 / D4 禁自动重试）。
            case "generate_video" ->
                    new ToolCapability(List.of("network", "external-send"), SideEffectType.EXTERNAL,
                            false, false, true, NetworkBehavior.EXTERNAL, "operation");
            case "ask_user" ->
                    new ToolCapability(List.of("user-input"), SideEffectType.READ_ONLY, true, true,
                            false, NetworkBehavior.NONE, "none");
            case "cron", "plugin", "skills", "capability_packs", "spawn", "agent", "collaborate", "task_board",
                 "harness", "rate_agent", "vote_leader", "team" ->
                    new ToolCapability(List.of("orchestration"), SideEffectType.EXTERNAL, true, true,
                            true, NetworkBehavior.GUARDED, "operation");
            case "subagent_control" ->
                    new ToolCapability(List.of("task-control", "read"), SideEffectType.EXTERNAL, true, true,
                            false, NetworkBehavior.NONE, "operation");
            default -> unknown();
        };
    }

    /**
     * Conservative declaration used by third-party bridge tools. A plugin must
     * explicitly opt into a narrower contract; otherwise every invocation is
     * treated as an external side effect and enters the normal approval gate.
     */
    public static ToolCapability forPlugin(MapView metadata) {
        if (metadata == null || !metadata.declared()) {
            return new ToolCapability(List.of("external"), SideEffectType.EXTERNAL,
                    false, false, true, NetworkBehavior.EXTERNAL, "operation");
        }
        return new ToolCapability(metadata.capabilities(), metadata.sideEffectType(),
                metadata.supportsCancellation(), metadata.supportsIdempotency(),
                metadata.requiresSandbox(), metadata.networkBehavior(), "operation");
    }

    /** Small dependency-free view used when decoding plugin-provided metadata. */
    public interface MapView {
        List<String> capabilities();
        SideEffectType sideEffectType();
        boolean supportsCancellation();
        boolean supportsIdempotency();
        boolean requiresSandbox();
        NetworkBehavior networkBehavior();
        boolean declared();
    }

    public enum SideEffectType { READ_ONLY, FILE_WRITE, PROCESS, EXTERNAL, UNKNOWN }
    public enum NetworkBehavior { NONE, GUARDED, EXTERNAL, UNKNOWN }
}
