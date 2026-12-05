package com.zl.ai.gladosclaw.evolution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;
import lombok.Getter;
import lombok.Setter;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

@Getter
@Setter
/**
 * 梦境 sweep 的持久化调度与运行状态（FR-DR-R09 / DR-05）。
 *
 * <p>Gateway 的 DreamingScheduler 每次调度/执行后原子写入
 * {@code memory/dreaming/state.json}（带 schemaVersion）；CLI
 * {@code glados memory status --deep} 读取同一文件，得到真实调度状态。</p>
 *
 * <p>DR-05：调度状态（schedulingState）与最近运行结果（lastRunStatus）分离；
 * 重排下一次任务不再用 "scheduled" 覆盖上次真实结果。</p>
 */
public final class DreamingState {

    private long lastRunAtMs;
    private String lastRunStatus = "never_run";
    private String updatedAt;
    private String schedulingState = "never_started";
    private long lastSuccessAtMs;
    private long nextScheduledAtMs;

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .enable(SerializationFeature.INDENT_OUTPUT)
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    public static Path stateFile(String workspace) {
        return Paths.get(workspace, "memory", "dreaming", "state.json");
    }

    /** 读取状态；文件缺失/损坏时返回默认状态（never_run）。 */
    public static DreamingState load(String workspace) {
        DreamingState state = new DreamingState();
        try {
            Path file = stateFile(workspace);
            if (!java.nio.file.Files.exists(file)) return state;
            var read = AtomicJsonStore.readVersioned(file, MAPPER, 1, DreamingState.class);
            if (read.data() != null) {
                state = read.data();
                if (state.schedulingState == null) state.schedulingState = "never_started";
            }
            return state;
        } catch (Exception e) {
            return state;
        }
    }

    /** 原子写入状态（带 schemaVersion；失败由调用方日志兜底）。 */
    public void save(String workspace) {
        try {
            AtomicJsonStore.writeVersioned(stateFile(workspace), MAPPER, 1, this);
        } catch (Exception ignored) {
            // 状态写失败不影响 sweep 本身（失败不阻塞回复）
        }
    }

    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("lastRunAtMs", lastRunAtMs == 0 ? null : lastRunAtMs);
        map.put("lastRunStatus", lastRunStatus);
        map.put("updatedAt", updatedAt);
        map.put("schedulingState", schedulingState);
        map.put("lastSuccessAtMs", lastSuccessAtMs == 0 ? null : lastSuccessAtMs);
        map.put("nextScheduledAtMs", nextScheduledAtMs == 0 ? null : nextScheduledAtMs);
        return map;
    }

}
