package com.zl.ai.gladosclaw.harness.graph;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.collaboration.SharedContext;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.io.File;
import java.nio.file.Paths;
import java.util.Map;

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

    public void save(String executionId, SharedContext context) {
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
            MAPPER.writeValue(f, node);
            logger.info("Checkpoint saved", Map.of("executionId", executionId, "file", f.getPath()));
        } catch (Exception e) {
            logger.warn("Checkpoint save failed", Map.of("executionId", executionId, "error", e.getMessage()));
        }
    }
}
