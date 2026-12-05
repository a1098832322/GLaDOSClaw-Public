package com.zl.ai.gladosclaw.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.util.FileWriteCoordinator;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 模型变更审计日志（通用生图架构 §7）：把「谁在什么时候改了模型的哪些字段」追加到
 * {@code {workspace}/config/models-changelog.jsonl}。
 *
 * <p>三条硬约束：</p>
 * <ul>
 *   <li><b>只记字段名与变更前后的值摘要，绝不记 API Key</b>——凭证类字段统一记为
 *       {@code "<已设置>"/"<未设置>"}，避免审计日志变成泄密渠道；</li>
 *   <li><b>追加失败不得影响保存</b>：写盘异常只记日志，因为审计是伴随动作，
 *       不能因为日志写不了就让用户改不了配置；</li>
 *   <li><b>append-only</b>：不覆盖、不改写历史行。</li>
 * </ul>
 */
public final class ModelChangeLog {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("config");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 需要脱敏的字段名（比较时忽略大小写）：只记录是否设置，不记录值。 */
    private static final List<String> SECRET_HINTS =
            List.of("apikey", "api_key", "token", "secret", "password", "authorization");

    private final Path logFile;

    /** 默认位置：{@code {workspace}/config/models-changelog.jsonl}。 */
    public ModelChangeLog(String workspaceDir) {
        this(Path.of(workspaceDir == null || workspaceDir.isBlank() ? "." : workspaceDir,
                "config", "models-changelog.jsonl"));
    }

    public ModelChangeLog(Path logFile) {
        this.logFile = logFile;
    }

    public Path logFile() {
        return logFile;
    }

    /**
     * 记录一次模型变更。
     *
     * @param actor       操作者（团队用户名为准；匿名时由调用方给可读占位）
     * @param model       模型名
     * @param action      动作：create / update / delete / enable / disable / self-check
     * @param changedFields 字段名 → 变更后值（凭证字段自动脱敏）
     * @param previous    变更前的同名视图（可为空）；用于 diff
     */
    public void record(String actor, String model, String action,
                       Map<String, Object> changedFields, Map<String, Object> previous) {
        Map<String, Object> diff = new LinkedHashMap<>();
        if (changedFields != null) {
            for (Map.Entry<String, Object> entry : changedFields.entrySet()) {
                Object before = previous == null ? null : previous.get(entry.getKey());
                if (Objects.equals(before, entry.getValue())) continue;
                diff.put(entry.getKey(), redact(entry.getKey(), entry.getValue()));
            }
        }
        ObjectNode line = MAPPER.createObjectNode();
        line.put("at", Instant.now().toString());
        line.put("actor", actor == null || actor.isBlank() ? "unknown" : actor);
        line.put("model", model == null ? "" : model);
        line.put("action", action == null ? "update" : action);
        ObjectNode changed = line.putObject("changedFields");
        diff.forEach((key, value) -> changed.set(key, MAPPER.valueToTree(value)));
        List<String> fields = new ArrayList<>(diff.keySet());
        line.set("fields", MAPPER.valueToTree(fields));
        append(line);
    }

    private static Object redact(String field, Object value) {
        if (field == null) return value;
        String lower = field.toLowerCase(java.util.Locale.ROOT);
        for (String hint : SECRET_HINTS) {
            if (lower.contains(hint)) {
                boolean present = value != null && !String.valueOf(value).isBlank();
                return present ? "<已设置>" : "<未设置>";
            }
        }
        return value == null ? null : String.valueOf(value);
    }

    private void append(ObjectNode line) {
        String content = line.toString() + System.lineSeparator();
        try {
            synchronized (FileWriteCoordinator.lockFor(logFile)) {
                Path parent = logFile.toAbsolutePath().getParent();
                if (parent != null) Files.createDirectories(parent);
                Files.writeString(logFile, content, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }
        } catch (IOException | RuntimeException e) {
            // 审计失败不阻断保存：如实记日志，让用户仍能改配置
            logger.warn("Model changelog append failed", Map.of(
                    "file", String.valueOf(logFile),
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }
}
