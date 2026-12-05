package com.zl.ai.gladosclaw.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 保存每个对话会话当前的执行轮次（turnId / rootExecutionId）及其终态。
 *
 * <p>主对话的状态栏只展示“当前轮次”归属的执行对象，因此服务端必须给出稳定的
 * 轮次归属，而不是让前端按时间或页面顺序推断。本注册表在每次主执行获取执行上下文时
 * 记录轮次，在该轮执行结束后写入终态。</p>
 *
 * <p>两条硬约束：</p>
 * <ul>
 *   <li><b>终态优先</b>：一个轮次一旦落为终态，后续刷新或重放不得再把它改回运行中；</li>
 *   <li><b>刷新可恢复</b>：轮次写入工作空间状态文件，页面刷新或进程重启后仍能恢复当前轮次；
 *       进程重启时仍未确认终态的轮次按 {@code RECOVERY_REQUIRED} 处理，不伪装成运行中。</li>
 * </ul>
 */
public class TurnRegistry {

    /** 持久化文档 schema 版本。 */
    public static final int PERSISTENCE_SCHEMA_VERSION = 1;

    public static final String STATE_RUNNING = "RUNNING";
    public static final String STATE_COMPLETED = "COMPLETED";
    public static final String STATE_FAILED = "FAILED";
    public static final String STATE_CANCELLED = "CANCELLED";
    /** 服务重启时轮次未确认终态，需要人工核查（与子代理任务的恢复语义一致）。 */
    public static final String STATE_RECOVERY_REQUIRED = "RECOVERY_REQUIRED";

    /** 内存中保留的会话轮次上限，避免长期运行后无界增长。 */
    private static final int MAX_TRACKED_SESSIONS = 500;

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent");
    private static final ObjectMapper JSON = new ObjectMapper();

    /** 一个对话轮次的对外快照。 */
    public record TurnSnapshot(String turnId, String rootExecutionId, String sessionId,
                               String state, long startedAt, long updatedAt, long endedAt) {

        /** 是否已处于终态；终态不可被后续刷新改写回运行中。 */
        public boolean terminal() {
            return !STATE_RUNNING.equals(state);
        }

        ObjectNode toJson() {
            ObjectNode node = JSON.createObjectNode();
            node.put("turnId", turnId);
            node.put("rootExecutionId", rootExecutionId);
            node.put("state", state);
            node.put("startedAt", startedAt);
            node.put("updatedAt", updatedAt);
            node.put("endedAt", endedAt);
            return node;
        }
    }

    private final Path persistencePath;
    private final ConcurrentHashMap<String, TurnSnapshot> bySession = new ConcurrentHashMap<>();

    public TurnRegistry(Path persistencePath) {
        this.persistencePath = persistencePath;
        load();
    }

    /**
     * 开始新一轮并把它设为该会话的当前轮次。
     *
     * <p>同一会话连续开始新轮次时，旧轮次被新轮次覆盖（旧轮次已结束）；新轮次始终以
     * {@link #STATE_RUNNING} 开始，不做“同一 root 复用”推断。</p>
     *
     * @param sessionKey      会话标识
     * @param rootExecutionId 本轮主执行根 ID；为空时只记录会话占位轮次
     * @return 新轮次快照
     */
    public TurnSnapshot begin(String sessionKey, String rootExecutionId) {
        String key = normalize(sessionKey);
        long now = System.currentTimeMillis();
        TurnSnapshot turn = new TurnSnapshot(
                "t-" + UUID.randomUUID().toString().substring(0, 8),
                rootExecutionId == null ? "" : rootExecutionId,
                key, STATE_RUNNING, now, now, 0L);
        bySession.put(key, turn);
        pruneIfNeeded();
        persist();
        return turn;
    }

    /**
     * 结束当前轮次并写入终态。
     *
     * <p>只有仍然运行中、且 rootExecutionId 匹配的轮次才会被改写；已经落为终态的轮次
     * 保持不变（终态优先），未知轮次调用是空操作。</p>
     *
     * @param sessionKey      会话标识
     * @param rootExecutionId 本轮主执行根 ID
     * @param state           终态，见 {@link #STATE_COMPLETED} 等常量；传入运行中视为无效
     * @return 结束后的快照；无匹配轮次时返回该会话当前快照（可能为 null）
     */
    public TurnSnapshot complete(String sessionKey, String rootExecutionId, String state) {
        String key = normalize(sessionKey);
        String terminalState = state == null || state.isBlank() || STATE_RUNNING.equals(state)
                ? STATE_FAILED : state;
        TurnSnapshot updated = bySession.computeIfPresent(key, (ignored, existing) -> {
            if (existing.terminal() || !matches(existing, rootExecutionId)) return existing;
            long now = System.currentTimeMillis();
            return new TurnSnapshot(existing.turnId(), existing.rootExecutionId(), existing.sessionId(),
                    terminalState, existing.startedAt(), now, now);
        });
        if (updated != null && updated.terminal()) persist();
        return updated;
    }

    /** 读取会话当前轮次；从未开始时返回 null（调用方据此区分“无轮次”和“查询失败”）。 */
    public TurnSnapshot current(String sessionKey) {
        return bySession.get(normalize(sessionKey));
    }

    /** 当前跟踪的会话数，供测试与观测使用。 */
    public int trackedSessionCount() {
        return bySession.size();
    }

    private static boolean matches(TurnSnapshot turn, String rootExecutionId) {
        if (rootExecutionId == null || rootExecutionId.isBlank()) return true;
        return rootExecutionId.equals(turn.rootExecutionId());
    }

    private static String normalize(String sessionKey) {
        return sessionKey == null || sessionKey.isBlank() ? "default" : sessionKey;
    }

    private void pruneIfNeeded() {
        if (bySession.size() <= MAX_TRACKED_SESSIONS) return;
        List<Map.Entry<String, TurnSnapshot>> entries = bySession.entrySet().stream()
                .sorted(Comparator.comparingLong(entry -> entry.getValue().updatedAt()))
                .limit(Math.max(1, bySession.size() - MAX_TRACKED_SESSIONS))
                .toList();
        for (Map.Entry<String, TurnSnapshot> entry : entries) {
            // 只淘汰已结束的旧会话，运行中的轮次保留，避免刚建立的轮次被挤掉。
            if (entry.getValue().terminal()) bySession.remove(entry.getKey(), entry.getValue());
        }
    }

    private void persist() {
        if (persistencePath == null) return;
        try {
            ObjectNode root = JSON.createObjectNode();
            ObjectNode sessions = root.putObject("sessions");
            bySession.forEach((key, turn) -> sessions.set(key, turn.toJson()));
            AtomicJsonStore.writeVersioned(persistencePath, JSON, PERSISTENCE_SCHEMA_VERSION, root);
        } catch (IOException | RuntimeException e) {
            logger.warn("Failed to persist turn registry", Map.of(
                    "path", persistencePath.toString(),
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    private void load() {
        if (persistencePath == null) return;
        String json = AtomicJsonStore.readOrNull(persistencePath);
        if (json == null || json.isBlank()) return;
        try {
            JsonNode root = JSON.readTree(json);
            int version = root.path(AtomicJsonStore.SCHEMA_VERSION_FIELD).asInt(1);
            if (version > PERSISTENCE_SCHEMA_VERSION) {
                logger.warn("Ignoring unsupported turn registry schema", Map.of(
                        "path", persistencePath.toString(), "schemaVersion", String.valueOf(version)));
                return;
            }
            JsonNode sessions = root.path("sessions");
            if (!sessions.isObject()) return;
            long now = System.currentTimeMillis();
            sessions.fields().forEachRemaining(entry -> {
                JsonNode node = entry.getValue();
                if (!node.isObject()) return;
                String state = node.path("state").asText(STATE_RUNNING);
                long endedAt = node.path("endedAt").asLong(0L);
                // 进程重启时仍未确认终态的轮次不能显示为运行中：按“恢复待确认”落库。
                if (STATE_RUNNING.equals(state)) {
                    state = STATE_RECOVERY_REQUIRED;
                    endedAt = now;
                }
                TurnSnapshot restored = new TurnSnapshot(
                        node.path("turnId").asText(""),
                        node.path("rootExecutionId").asText(""),
                        entry.getKey(), state,
                        node.path("startedAt").asLong(now),
                        node.path("updatedAt").asLong(now),
                        endedAt);
                if (restored.turnId().isBlank()) return;
                bySession.put(entry.getKey(), restored);
            });
        } catch (Exception e) {
            logger.warn("Failed to load turn registry", Map.of(
                    "path", persistencePath.toString(),
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }
}
