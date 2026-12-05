package com.zl.ai.gladosclaw.harness.microkernel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import lombok.RequiredArgsConstructor;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 微内核任务规划器：用 LLM 将目标拆解为若干工作单元，失败时回退为单任务。
 */
@RequiredArgsConstructor
public class Planner {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("harness");
    private static final Pattern JSON_PATTERN = Pattern.compile("```(?:json)?\\s*([\\s\\S]*?)```");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final LLMProvider provider;
    private final String model;

    /**
     * 将目标拆解为任务列表。LLM 失败 → 单任务兜底。
     */
    public List<MicroTask> plan(String goal) {
        try {
            String system = "你是微内核任务规划器。将用户目标拆解为可并行/有依赖的工作单元。"
                    + "仅输出 JSON（不要其他文字），格式：{\"tasks\":[{\"id\":\"t1\",\"name\":\"...\",\"prompt\":\"...\","
                    + "\"role\":\"...\",\"requireApproval\":false,\"dependsOn\":[]}]}。"
                    + "requireApproval 仅在涉及删除/覆盖/生产部署/资金等高风险动作时设为 true。"
                    + "dependsOn 为前置任务 id 数组，无依赖则空数组。";
            List<Message> messages = new ArrayList<>();
            messages.add(new Message("system", system));
            messages.add(new Message("user", goal));
            LLMResponse resp = provider.chat(messages, Collections.emptyList(), model,
                    Map.of("max_tokens", 800, "temperature", 0.2,
                            "_usage_source", "harness", "_usage_origin", "Planner.plan"));
            if (resp != null && resp.getContent() != null) {
                List<MicroTask> tasks = parseTasks(resp.getContent());
                if (!tasks.isEmpty()) {
                    logger.info("Planner produced tasks", Map.of("count", tasks.size()));
                    return tasks;
                }
            }
        } catch (Exception e) {
            logger.warn("Planner LLM failed, falling back to single task",
                    Map.of("error", e.getMessage()));
        }
        MicroTask single = new MicroTask("t1", "主任务", goal);
        logger.info("Planner fallback to single task");
        return List.of(single);
    }

    private List<MicroTask> parseTasks(String content) {
        try {
            String json = extractJson(content);
            JsonNode root = MAPPER.readTree(json);
            JsonNode tasks = root.path("tasks");
            List<MicroTask> result = new ArrayList<>();
            if (tasks.isArray()) {
                for (JsonNode t : tasks) {
                    MicroTask task = new MicroTask(
                            t.path("id").asText("t" + result.size()),
                            t.path("name").asText("任务"),
                            t.path("prompt").asText(""));
                    task.setRole(t.path("role").asText("worker"));
                    task.setRequireApproval(t.path("requireApproval").asBoolean(false));
                    if (t.path("dependsOn").isArray()) {
                        List<String> deps = new ArrayList<>();
                        t.path("dependsOn").forEach(d -> deps.add(d.asText()));
                        task.setDependsOn(deps);
                    }
                    result.add(task);
                }
            }
            return result;
        } catch (Exception e) {
            logger.warn("Planner JSON parse failed", Map.of("error", e.getMessage()));
            return Collections.emptyList();
        }
    }

    private static String extractJson(String text) {
        Matcher m = JSON_PATTERN.matcher(text);
        if (m.find()) return m.group(1).trim();
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start >= 0 && end > start) return text.substring(start, end + 1);
        return text;
    }
}
