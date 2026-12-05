package com.zl.ai.gladosclaw.harness.graph;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.collaboration.SharedContext;
import com.zl.ai.gladosclaw.collaboration.workflow.WorkflowContext;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.io.File;
import java.nio.file.Paths;
import java.util.Map;
import java.util.LinkedHashMap;

/**
 * 图执行检查点（观察用 MVP）。
 *
 * <p>将执行后的共享上下文落盘到 {workspace}/harness-checkpoints/ 下。
 * 从失败节点恢复需要 WorkflowEngine 支持 checkpoint 预填钩子，当前版本记录为后续增强点。
 */
public class CheckpointStore {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("harness");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final String dir;

    public CheckpointStore(String workspace) {
        this.dir = Paths.get(workspace, "harness-checkpoints").toString();
    }

    /** @return 是否成功落盘 */
    public boolean save(String executionId, SharedContext context) {
        return save(executionId, context, null);
    }

    /**
     * 保存检查点。
     *
     * @return 是否成功落盘。调用方在"中止后依赖该检查点恢复"的场景必须检查返回值，
     *         否则会把写入失败当成"已保存"（ARCH-P3-01）
     */
    public boolean save(String executionId, SharedContext context, WorkflowContext workflowContext) {
        try {
            File f = new File(dir, executionId + ".json");
            f.getParentFile().mkdirs();
            ObjectNode node = MAPPER.createObjectNode();
            node.put("executionId", executionId);
            node.put("topic", context.getTopic());
            node.put("conclusion", context.getFinalConclusion());
            node.put("tokensUsed", context.getTotalTokensUsed());
            ArrayNode msgs = node.putArray("messages");
            context.getHistory().forEach(m -> msgs.add(m.getContent()));
            if (workflowContext != null) {
                ObjectNode completed = node.putObject("completedNodes");
                workflowContext.getNodeResults().forEach((id, result) -> {
                    if (result != null && result.isSuccess()) completed.put(id, result.getResult());
                });
            }
            MAPPER.writeValue(f, node);
            logger.info("Checkpoint saved", Map.of("executionId", executionId, "file", f.getPath()));
            return true;
        } catch (Exception e) {
            logger.warn("Checkpoint save failed", Map.of("executionId", executionId, "error", e.getMessage()));
            return false;
        }
    }

    /** Load only completed node outputs; malformed checkpoints are ignored safely. */
    public boolean restore(String executionId, SharedContext context) {
        try {
            File f = new File(dir, executionId + ".json");
            if (!f.isFile()) return false;
            com.fasterxml.jackson.databind.JsonNode node = MAPPER.readTree(f);
            com.fasterxml.jackson.databind.JsonNode completed = node.get("completedNodes");
            if (completed == null || !completed.isObject()) return false;
            Map<String, String> restored = new LinkedHashMap<>();
            completed.fields().forEachRemaining(entry -> restored.put(entry.getKey(),
                    entry.getValue().isNull() ? null : entry.getValue().asText()));
            context.setMeta("checkpoint.completedNodes", restored);
            return true;
        } catch (Exception e) {
            logger.warn("Checkpoint restore failed", Map.of("executionId", executionId, "error", e.getMessage()));
            return false;
        }
    }
}
